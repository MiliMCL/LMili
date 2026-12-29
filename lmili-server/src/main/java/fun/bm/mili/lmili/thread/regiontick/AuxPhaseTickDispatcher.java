package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegionScheduler;
import io.papermc.paper.threadedregions.TickRegions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.raid.Raid;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.border.WorldBorder;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.IntConsumer;

/**
 * 辅助 tick 阶段（raid / 逐玩家 world-border 收集等）的并行派发，
 * 接入 LMili 统一调度：slice 任务走
 * {@link ChunkTickDispatcher#executeSlice} 公平队列（份额由
 * {@link ParallelPhaseThresholds#sliceTasks()} 给出，与 spawn /
 * broadcast 同一配额口径），tick 线程作一个 pull 参与者，join 走
 * help-queued（队列饱和时 tick 线程先帮跑本 region 排队任务，
 * 不干等）。不起线程、不建线程池、无 serial 配置开关：低于阈值
 * 或调度未就绪时在 tick 线程上逐项执行同一 body（内部安全
 * 回退，与 entity/spawn 的阈值回退同类），不是可配置的串行模式。
 *
 * <h3>分区与 merge 语义</h3>
 * <ul>
 *   <li>分区：下标 pull-range（range = 参与者数 × 8，游标原子
 *       认领，每项恰好一个执行者）；逐项异常隔离计数，不中断
 *       其余项（串行原版一处抛错会中断整段并穿透 tick，这里
 *       改为隔离 + 日志，与并行 entity/spawn/broadcast 口径一致）。</li>
 *   <li>上下文：worker 安装 region 所有权 +
 *       {@link RegionDataThreadLocal}，save/restore 不抹外层；
 *       内联兜底跑回提交者线程时不安装。</li>
 *   <li>实体结构变更（{@code deferEntityOps=true} 时）：每参与者
 *       一条 {@link DeferredEntityOps} 队列 + 阶段序号源，join
 *       后由 tick 线程 {@code drainMerged} 按 defer 发生顺序
 *       串行合并，存储结构变更不并发。</li>
 *   <li>straggler 栅栏未清时整段在 tick 线程串行执行（与栅栏
 *       前的原版行为一致），不让新 worker 与未结束 slice 并发
 *       写同一批 chunk/实体。</li>
 * </ul>
 */
public final class AuxPhaseTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final LongAdder PHASES = new LongAdder();
    private static final LongAdder PARALLEL_PHASES = new LongAdder();
    private static final LongAdder ITEMS = new LongAdder();
    private static final LongAdder ERRORS = new LongAdder();
    private static final LongAdder RAID_PARALLEL_PHASES = new LongAdder();
    private static final LongAdder RAID_FALLBACKS = new LongAdder();

    private AuxPhaseTickDispatcher() {
    }

    /** 参与者数（含 tick 线程）：份额配额与工作量双上限。 */
    static int participantsFor(final int itemCount, final int minParallelItems,
                               final int sliceTasks) {
        if (itemCount < Math.max(2, minParallelItems)) {
            return 1;
        }
        // 每参与者至少 2 项，否则 join 固定成本吃掉收益。
        final int byWork = Math.max(1, itemCount / 2);
        return Math.max(1, Math.min(Math.max(1, sliceTasks) + 1, byWork));
    }

    /** pull-range 大小：range 数 = 参与者 × 8，尾巴界于一个 range。 */
    static int rangeSizeFor(final int itemCount, final int participants) {
        final int ranges = Math.max(1, participants) * 8;
        return Math.max(1, (itemCount + ranges - 1) / ranges);
    }

    /**
     * 对 {@code [0, itemCount)} 逐项执行 {@code body}：达到
     * {@code minParallelItems} 且统一调度就绪时 pull-range 并行，
     * 否则 tick 线程串行。调用方必须在 region tick 线程上调用，
     * 且 {@code body} 的逐项写集必须互不重叠（或重叠写已由
     * 调用方证明同值/可交换）；共享结构变更走
     * {@code deferEntityOps} 的 merge drain。
     */
    public static void runPull(final long regionId,
                               @NotNull final RegionizedWorldData regionData,
                               @NotNull final String label,
                               final int itemCount,
                               final int minParallelItems,
                               final boolean deferEntityOps,
                               @NotNull final IntConsumer body) {
        if (itemCount <= 0) {
            return;
        }
        PHASES.increment();
        ITEMS.add(itemCount);
        final var region = TickRegionScheduler.getCurrentRegion();
        final int participants = participantsFor(itemCount, minParallelItems,
                ParallelPhaseThresholds.sliceTasks());
        if (participants <= 1 || region == null
                || RegionTickDispatcher.getInstance() == null
                || ChunkTickDispatcher.hasActiveStraggler(regionId)) {
            runSerial(label, regionId, itemCount, body);
            return;
        }
        PARALLEL_PHASES.increment();

        final int rangeSize = rangeSizeFor(itemCount, participants);
        final AtomicInteger cursor = new AtomicInteger();
        final AtomicInteger errors = new AtomicInteger();
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final Thread submitter = Thread.currentThread();
        final AtomicLong sequence = deferEntityOps ? new AtomicLong() : null;
        @SuppressWarnings("unchecked")
        final List<Runnable>[] deferredQueues = deferEntityOps
                ? new List[participants] : null;
        if (deferredQueues != null) {
            for (int i = 0; i < participants; i++) {
                deferredQueues[i] = new ArrayList<>();
            }
        }
        // latch 只计提交的 slice 任务（参与者 0 是 tick 线程本身）。
        final CountDownLatch latch = new CountDownLatch(participants - 1);
        final boolean[] submitted = new boolean[participants];
        try {
            for (int p = 1; p < participants; p++) {
                final int participant = p;
                final Runnable task = () -> {
                    try {
                        runParticipant(participant, region, regionData, label,
                                regionId, itemCount, rangeSize, cursor, body,
                                submitter, sequence,
                                deferredQueues == null ? null
                                        : deferredQueues[participant],
                                errors, firstError);
                    } finally {
                        latch.countDown();
                    }
                };
                submitted[p] = true;
                try {
                    ChunkTickDispatcher.executeSliceHelpable(regionId, task);
                } catch (final RejectedExecutionException rejected) {
                    LOGGER.error("[AuxPhase] {} slice submission rejected in "
                            + "region #{}; running inline", label, regionId,
                            rejected);
                    task.run();
                }
            }
            runParticipant(0, region, regionData, label, regionId, itemCount,
                    rangeSize, cursor, body, submitter, sequence,
                    deferredQueues == null ? null : deferredQueues[0],
                    errors, firstError);
        } finally {
            for (int p = 1; p < participants; p++) {
                if (!submitted[p]) {
                    latch.countDown();
                }
            }
            ChunkTickDispatcher.awaitWorkersHelpQueued(latch, label, regionId);
            if (deferredQueues != null) {
                final int drainErrors = DeferredEntityOps.drainMerged(
                        deferredQueues,
                        t -> LOGGER.error("[AuxPhase] {} deferred entity op "
                                + "failed in region #{}", label, regionId, t));
                if (drainErrors > 0) {
                    errors.addAndGet(drainErrors);
                }
            }
        }
        if (errors.get() > 0) {
            ERRORS.add(errors.get());
            LOGGER.error("[AuxPhase] {} parallel phase had {} error(s) in "
                    + "region #{} (first error logged above)",
                    label, errors.get(), regionId);
        }
    }

    private static void runSerial(final String label, final long regionId,
                                  final int itemCount,
                                  final IntConsumer body) {
        int errors = 0;
        for (int i = 0; i < itemCount; i++) {
            try {
                body.accept(i);
            } catch (final Throwable t) {
                errors++;
                LOGGER.error("[AuxPhase] {} item {} failed in region #{}",
                        label, i, regionId, t);
            }
        }
        if (errors > 0) {
            ERRORS.add(errors);
        }
    }

    private static void runParticipant(
            final int participant,
            final io.papermc.paper.threadedregions.ThreadedRegionizer
                    .ThreadedRegion<TickRegions.TickRegionData,
                    TickRegions.TickRegionSectionData> region,
            final RegionizedWorldData regionData,
            final String label, final long regionId, final int itemCount,
            final int rangeSize, final AtomicInteger cursor,
            final IntConsumer body, final Thread submitter,
            final AtomicLong sequence, final List<Runnable> deferredQueue,
            final AtomicInteger errors,
            final AtomicReference<Throwable> firstError) {
        final Thread cur = Thread.currentThread();
        final boolean installContext = cur != submitter;
        final var previousRegion = installContext
                && cur instanceof fun.bm.mili.lmili.thread.scheduler
                        .MiliTickThread w0 ? w0.currentTickingRegion : null;
        final var previousWorldData = installContext
                && cur instanceof fun.bm.mili.lmili.thread.scheduler
                        .MiliTickThread w1
                ? w1.currentTickingWorldRegionizedData : null;
        final RegionizedWorldData previousRegionData =
                RegionDataThreadLocal.getCurrent();
        final List<Runnable> previousQueue = DeferredEntityOps.QUEUE.get();
        final java.util.Set<Object> previousPending =
                DeferredEntityOps.PENDING_ADDS.get();
        final AtomicLong previousSequence = sequence == null ? null
                : DeferredEntityOps.installSequenceSource(sequence);
        Boolean previousWorker = null;
        boolean workerEntered = false;
        try {
            if (installContext && cur instanceof fun.bm.mili.lmili.thread
                    .scheduler.MiliTickThread worker) {
                worker.currentTickingRegion = region;
                worker.currentTickingWorldRegionizedData = regionData;
                worker.setRegionOwnership(regionId,
                        Math.max(1L, region.getData().getCurrentTick()));
            }
            RegionDataThreadLocal.setCurrent(regionData);
            if (deferredQueue != null) {
                previousWorker = DeferredEntityOps
                        .enterParallelWorker(installContext);
                workerEntered = true;
                DeferredEntityOps.QUEUE.set(deferredQueue);
                DeferredEntityOps.PENDING_ADDS.set(
                        java.util.Collections.newSetFromMap(
                                new java.util.IdentityHashMap<>()));
            }
            int from;
            while ((from = cursor.getAndAdd(rangeSize)) < itemCount) {
                final int to = Math.min(from + rangeSize, itemCount);
                for (int i = from; i < to; i++) {
                    try {
                        body.accept(i);
                    } catch (final Throwable t) {
                        errors.incrementAndGet();
                        if (firstError.compareAndSet(null, t)) {
                            LOGGER.error("[AuxPhase] {} item {} failed in "
                                    + "region #{} participant {}",
                                    label, i, regionId, participant, t);
                        }
                    }
                }
            }
        } catch (final Throwable t) {
            errors.incrementAndGet();
            if (firstError.compareAndSet(null, t)) {
                LOGGER.error("[AuxPhase] {} participant {} install/run "
                        + "failed in region #{}", label, participant,
                        regionId, t);
            }
        } finally {
            try {
                if (deferredQueue != null) {
                    DeferredEntityOps.restore(previousQueue);
                    if (workerEntered) {
                        DeferredEntityOps.exitParallelWorker(previousWorker);
                    }
                    DeferredEntityOps.restorePendingAdds(previousPending);
                    DeferredEntityOps.restoreSequenceSource(previousSequence);
                }
                RegionDataThreadLocal.setCurrent(previousRegionData);
                if (installContext && cur instanceof fun.bm.mili.lmili.thread
                        .scheduler.MiliTickThread worker) {
                    if (previousRegion != null) {
                        worker.setRegionOwnership(previousRegion.id,
                                Math.max(1L, previousRegion.getData()
                                        .getCurrentTick()));
                    } else {
                        worker.clearRegionOwnership();
                    }
                    worker.currentTickingRegion = previousRegion;
                    worker.currentTickingWorldRegionizedData =
                            previousWorldData;
                }
            } catch (final Throwable t) {
                errors.incrementAndGet();
                if (firstError.compareAndSet(null, t)) {
                    LOGGER.error("[AuxPhase] {} participant {} restore "
                            + "failed in region #{}", label, participant,
                            regionId, t);
                }
            }
        }
    }

    // ---- raid ----

    /**
     * {@code Raids.raidMap} 反射句柄：上游无 raid 列表访问器
     * （{@code get(id)} 需已知 id、{@code getUniqueId()} 是
     * 自增分配器不能用来枚举），枚举只能读该并发表。反射失败
     * （上游改名等）时整段回退原版 {@code raids.tick(level)}
     * 串行，语义不丢；与 ServerLevel 既有 targetingRange 反射
     * 同一口径。
     */
    private static volatile Field raidMapField;
    private static volatile boolean raidMapUnavailable;

    @SuppressWarnings("unchecked")
    private static Collection<Raid> raidSnapshot(final Raids raids) {
        if (raidMapUnavailable) {
            return null;
        }
        try {
            Field field = raidMapField;
            if (field == null) {
                field = Raids.class.getDeclaredField("raidMap");
                field.setAccessible(true);
                raidMapField = field;
            }
            final Object map = field.get(raids);
            final Object values = map.getClass()
                    .getMethod("values").invoke(map);
            return new ArrayList<>((Collection<Raid>) values);
        } catch (final ReflectiveOperationException | RuntimeException e) {
            raidMapUnavailable = true;
            LOGGER.warn("[AuxPhase] Raids.raidMap reflection unavailable; "
                    + "raid tick falls back to serial Raids.tick", e);
            return null;
        }
    }

    /**
     * 并行 raid tick，替代 region tick 里的 {@code raids.tick(level)}。
     *
     * <p>原版 {@code Raids.tick} 逐 raid：{@code ownsRaid} 过滤
     * （中心 chunk 属本 region，跨 region 本就并行）、raids
     * gamerule 关闭时 {@code stop()}、已停止则从表移除 +
     * {@code setDirty}、否则 {@code raid.tick(level)}。这里
     * 前置判定与移除在 tick 线程串行完成（merge 段），只有
     * {@code raid.tick} 本体按 raid 分区并行：每个 raid 的
     * bossbar/玩家集/英雄集/波次状态互不共享，spawnGroup 的
     * 实体添加经 DeferredEntityOps 在 join 后串行 drain。
     * 两个 raid 中心同 chunk 时可能争抢同一批村民/袭击者，
     * 整段回退原版串行。移除走反射表的 iterator.remove
     * （与原版同一移除点）；反射不可用同样回退原版。</p>
     */
    public static void tickRaids(@NotNull final ServerLevel level,
                                 final long regionId,
                                 @NotNull final RegionizedWorldData regionData) {
        final Raids raids = level.getRaids();
        final Collection<Raid> snapshot = raidSnapshot(raids);
        if (snapshot == null || snapshot.size() < 2) {
            if (snapshot == null) {
                RAID_FALLBACKS.increment();
            }
            raids.tick(level);
            return;
        }
        final boolean raidsEnabled = level.getGameRules().get(
                net.minecraft.world.level.gamerules.GameRules.RAIDS);
        final List<Raid> toTick = new ArrayList<>(snapshot.size());
        final java.util.Set<Long> centerChunks = new java.util.HashSet<>();
        boolean sharedCenterChunk = false;
        for (final Raid raid : snapshot) {
            if (!raid.ownsRaid(level)) {
                continue;
            }
            if (!raidsEnabled) {
                raid.stop();
            }
            if (raid.isStopped()) {
                // 移除与 setDirty 在 merge 段串行做（见下），此处只标记：
                // 用 toTick 之外的 stopped 列表收集。
                removeStoppedRaid(raids, raid);
                continue;
            }
            final long centerChunk = ((long) (raid.getCenter().getX() >> 4) << 32)
                    | ((raid.getCenter().getZ() >> 4) & 0xffffffffL);
            if (!centerChunks.add(centerChunk)) {
                sharedCenterChunk = true;
            }
            toTick.add(raid);
        }
        if (sharedCenterChunk || toTick.size() < 2) {
            // 已停止 raid 已在上面移除；剩余逐个 tick 与原版等价。
            for (final Raid raid : toTick) {
                raid.tick(level);
            }
            return;
        }
        RAID_PARALLEL_PHASES.increment();
        runPull(regionId, regionData, "raid-tick", toTick.size(), 2, true,
                index -> toTick.get(index).tick(level));
    }

    /**
     * 串行移除一个已停止 raid（原版 iterator.remove + setDirty
     * 的等价 merge 步）。反射表按 id 移除需要 raid 的 id，
     * 经 {@code Raids.getId} 反查；查不到（已被并发移除）则跳过。
     */
    private static void removeStoppedRaid(final Raids raids, final Raid raid) {
        final java.util.OptionalInt id = raids.getId(raid);
        if (id.isEmpty()) {
            return;
        }
        try {
            final Object map = raidMapField.get(raids);
            map.getClass().getMethod("remove", int.class)
                    .invoke(map, id.getAsInt());
            raids.setDirty();
        } catch (final ReflectiveOperationException | RuntimeException e) {
            // 移除失败不丢 raid：它留在表里，下一 tick 原版/并行
            // 前置判定会再试；但反射已证明不可靠，关掉并行路径。
            raidMapUnavailable = true;
            RAID_FALLBACKS.increment();
            LOGGER.warn("[AuxPhase] raid removal via reflection failed; "
                    + "raid tick falls back to serial Raids.tick", e);
        }
    }

    // ---- 逐玩家 world border ----

    /**
     * 收集本 region 玩家的 world border 并 tick：收集段逐玩家
     * 独立（读各自 CraftPlayer 的 border 引用），玩家多时按
     * 玩家分区并行、参与者本地 identity 集在 tick 线程合并；
     * border tick 本体是标量 extent 推进（至多一个 finish
     * 事件），去重后通常 1 个，串行 tick 不分区——分区收益
     * 为零且事件线程会变。原版顺序：先全收集再逐 border tick，
     * 这里保持。
     */
    public static void tickWorldBorders(
            @NotNull final List<ServerPlayer> localPlayers,
            final long regionId,
            @NotNull final RegionizedWorldData regionData) {
        final ServerPlayer[] players =
                localPlayers.toArray(new ServerPlayer[0]);
        final WorldBorder[] perPlayer = new WorldBorder[players.length];
        runPull(regionId, regionData, "world-border-collect",
                players.length, 32, false, index -> {
                    final org.bukkit.craftbukkit.CraftWorldBorder border =
                            (org.bukkit.craftbukkit.CraftWorldBorder) players[index]
                                    .getBukkitEntity().getWorldBorder();
                    perPlayer[index] = border == null ? null
                            : border.getHandle();
                });
        final java.util.Set<WorldBorder> borders =
                java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<>());
        for (final WorldBorder border : perPlayer) {
            if (border != null && borders.add(border)) {
                border.tick();
            }
        }
    }

    public static Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("aux_phase_phases", PHASES.sum());
        stats.put("aux_phase_parallel_phases", PARALLEL_PHASES.sum());
        stats.put("aux_phase_items", ITEMS.sum());
        stats.put("aux_phase_errors", ERRORS.sum());
        stats.put("aux_phase_raid_parallel_phases",
                RAID_PARALLEL_PHASES.sum());
        stats.put("aux_phase_raid_fallbacks", RAID_FALLBACKS.sum());
        return stats;
    }
}
