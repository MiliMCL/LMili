package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.ticks.LevelTicks;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToLongFunction;

/**
 * Block entity / scheduled tick / block event 三个阶段的 region 内并行
 * tick（「全部能并行 tick 的都并行」批次）。
 *
 * <p><b>现状（改造前）</b>：{@code ServerLevel.mili$tickRegion} 中
 * scheduled ticks（{@code LevelTicks.tick} block→fluid）与 block events
 * （{@code runBlockEvents}）在 chunk phase 之前串行，block entity
 * （{@code tickBlockEntities}）是 phase DAG 的最后一个节点但节点本体
 * 串行。三阶段与 chunk/entity 的相对顺序本类不改变：scheduled/block
 * event 仍在 chunk_random_tick 之前，block entity 仍在 entity_tick
 * 之后（DAG 显式边不变），只是阶段内部按空间 cell 并行。</p>
 *
 * <h3>共同机制（复用既有统一调度，不自创线程池）</h3>
 * <ul>
 *   <li>分区：64×64 方块 cell（与 entity phase 同粒度、与 chunk 对齐，
 *       一个 chunk section 恒落在单个 cell 内）。cell 内保持原顺序
 *       （BE 列表序 / scheduled DRAIN_ORDER / block event 插入序），
 *       cell 间并发。相邻方块的交互绝大多数落在同 cell 由同一参与者
 *       串行执行；跨 cell 边界的邻居更新/库存转移/活塞推动是与
 *       entity phase 同类的已记录残余（见各阶段注释）。</li>
 *   <li>执行：参与者 = tick 线程（0 号）+ slice worker，经
 *       {@link ChunkTickDispatcher#executeSlice} 进 FairSlice 公平队列
 *       （按 region 轮转），join 走
 *       {@link ChunkTickDispatcher#awaitWorkersHelpQueued}（help-queued，
 *       超时/中断不放行）。worker 安装 region/RegionData 上下文的方式
 *       与 EntityTickDispatcher 逐项一致。</li>
 *   <li>配额保留：cell 按工作量贪心分给参与者，tick 参与者权重 1、
 *       slice 参与者权重 2；tick 参与者拉完自己配额后须等全部 slice
 *       参与者真正开始才可偷取，slice 排队期间份额不被 tick 线程
 *       拉走（entity phase 同款语义）。</li>
 *   <li>merge：实体结构变更（add/remove/section move/mount）经
 *       {@link DeferredEntityOps} 按参与者队列 + 阶段序号合并，
 *       join 后由 tick 线程串行 drain，顺序 = defer 发生顺序；
 *       阶段专属 merge（BE pending 合并、block event 广播）见各方法。
 *       共享入队结构（{@code LevelTicks.schedule}、
 *       {@code RegionizedWorldData.pushBlockEvent/addBlockEntityTicker}）
 *       在 0003 patch 中改为 synchronized 短临界区，worker 并发入队
 *       不再竞态（这同时修复 chunk/entity phase 既有的同类竞态）。</li>
 *   <li>阈值：基础阈值随活跃 region 聚合压力缩放（同 entity 阈值
 *       公式口径：{@code clamp(ceil(base/sqrt(R/T)), min, base)}），
 *       多 region 时小 region 的三阶段工作不再整段压回 tick 线程；
 *       低于阈值 / 单 cell / straggler fence 期间走原串行路径
 *       （内部安全回退，非配置开关，并行恒开）。</li>
 *   <li>异常：首个异常记录后参与者停止拉新 cell（对齐原版串行
 *       中止语义），join + drain + merge 完成后在 tick 线程重抛；
 *       BE 原版的 crash-report 包装不保留，异常本体不变。</li>
 * </ul>
 */
public final class BlockPhaseTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** cell 边长（方块），与 entity phase 的 64 格 cell 一致。 */
    static final int CELL_SHIFT = 6;

    // 基础并行阈值 / 聚合缩放下限 / 每参与者最少工作量。
    // BE tick 单项成本最高（熔炉/漏斗/刷怪笼），阈值最低；
    // scheduled tick 单项便宜且红石顺序敏感，阈值最高；
    // block event 通常个位数、活塞机才成百，阈值居中。
    static final int BLOCK_ENTITY_BASE_THRESHOLD = 48;
    static final int BLOCK_ENTITY_MIN_THRESHOLD = 12;
    static final int BLOCK_ENTITY_MIN_PER_PARTICIPANT = 16;
    static final int SCHEDULED_BASE_THRESHOLD = 128;
    static final int SCHEDULED_MIN_THRESHOLD = 32;
    static final int SCHEDULED_MIN_PER_PARTICIPANT = 32;
    static final int BLOCK_EVENT_BASE_THRESHOLD = 24;
    static final int BLOCK_EVENT_MIN_THRESHOLD = 8;
    static final int BLOCK_EVENT_MIN_PER_PARTICIPANT = 8;

    /**
     * 必须串行的 BE 类型（registry id）：持有 level/region 级共享
     * 可变状态或跨 cell 作用于玩家/实体的类型。其余（含漏斗、熔炉、
     * 刷怪笼、营火、酿造台、合成器、移动活塞等）按 cell 并行；
     * 未知/模组类型默认并行（与 entity phase 未知类型默认并行同口径）。
     *
     * <ul>
     *   <li>beacon/conduit：周期性给范围内全部玩家上效果，跨 cell 写实体。</li>
     *   <li>end_gateway/end_portal：传送实体跨 region，结构变更不可延迟合并。</li>
     *   <li>command_block 系列：执行命令，任意全局副作用。</li>
     *   <li>sculk_shrieker/sculk_catalyst/sculk_sensor/
     *       calibrated_sculk_sensor：共享 game event 分发队列。</li>
     *   <li>trial_spawner/vault：追踪范围内玩家集合并发奖/刷怪，
     *       玩家集合读写跨 cell。</li>
     * </ul>
     */
    private static final Set<String> SERIAL_BLOCK_ENTITY_TYPES = Set.of(
            "minecraft:beacon",
            "minecraft:conduit",
            "minecraft:end_gateway",
            "minecraft:end_portal",
            "minecraft:command_block",
            "minecraft:chain_command_block",
            "minecraft:repeating_command_block",
            "minecraft:sculk_shrieker",
            "minecraft:sculk_catalyst",
            "minecraft:sculk_sensor",
            "minecraft:calibrated_sculk_sensor",
            "minecraft:trial_spawner",
            "minecraft:vault");

    // ---- 指标（静态 getter 供诊断读取；接线进 /miperf 需改
    // RegionTickDispatcher，本批次不碰该共享文件） ----
    private static final LongAdder BLOCK_ENTITY_PHASES = new LongAdder();
    private static final LongAdder BLOCK_ENTITY_ITEMS = new LongAdder();
    private static final LongAdder BLOCK_ENTITY_SERIAL_ITEMS = new LongAdder();
    private static final LongAdder SCHEDULED_PHASES = new LongAdder();
    private static final LongAdder SCHEDULED_ITEMS = new LongAdder();
    private static final LongAdder BLOCK_EVENT_PHASES = new LongAdder();
    private static final LongAdder BLOCK_EVENT_ITEMS = new LongAdder();
    private static final LongAdder BELOW_THRESHOLD = new LongAdder();
    private static final LongAdder PHASE_ERRORS = new LongAdder();
    private static final AtomicInteger LAST_PARTICIPANTS = new AtomicInteger();

    private BlockPhaseTickDispatcher() {
    }

    public static Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("block_entity_phases", BLOCK_ENTITY_PHASES.sum());
        stats.put("block_entity_items", BLOCK_ENTITY_ITEMS.sum());
        stats.put("block_entity_serial_items", BLOCK_ENTITY_SERIAL_ITEMS.sum());
        stats.put("scheduled_phases", SCHEDULED_PHASES.sum());
        stats.put("scheduled_items", SCHEDULED_ITEMS.sum());
        stats.put("block_event_phases", BLOCK_EVENT_PHASES.sum());
        stats.put("block_event_items", BLOCK_EVENT_ITEMS.sum());
        stats.put("block_phase_below_threshold", BELOW_THRESHOLD.sum());
        stats.put("block_phase_errors", PHASE_ERRORS.sum());
        stats.put("block_phase_last_participants", LAST_PARTICIPANTS.get());
        return stats;
    }

    // ================= 纯函数（单测覆盖） =================

    /**
     * 聚合自适应阈值：与 entity 候选阈值同公式。R≤T（单/少 region）
     * 或控制器关闭时恒为 base，大负载行为不回退；多 region 时按
     * sqrt(R/T) 收缩到 min 下限为止。
     */
    static int adaptiveThreshold(final int base, final int min,
                                 final int activeRegions, final int tickThreads,
                                 final boolean controllerEnabled) {
        if (!controllerEnabled || activeRegions <= Math.max(1, tickThreads)) {
            return base;
        }
        final double aggregate = (double) activeRegions / Math.max(1, tickThreads);
        final int scaled = (int) Math.ceil(base / Math.sqrt(aggregate));
        return Math.max(min, Math.min(base, scaled));
    }

    private static int currentThreshold(final int base, final int min) {
        return adaptiveThreshold(base, min,
                AdaptiveSliceParallelism.currentActiveRegionEstimate(),
                RegionTickPoolConfig.tickThreadCount(),
                AdaptiveSliceParallelism.isEnabled());
    }

    /** 参与者数：工作量 / cell 数 / slice 份额三重上限，至少 2。 */
    static int participants(final int total, final int cells,
                            final int minPerParticipant, final int sliceWorkers) {
        final int byWork = Math.max(2,
                (total + minPerParticipant - 1) / Math.max(1, minPerParticipant));
        return Math.max(2, Math.min(byWork,
                Math.min(Math.max(2, cells), sliceWorkers + 1)));
    }

    /**
     * 配额分配：cell（已按 size 降序）贪心分给当前 deficit 最大者，
     * tick 参与者权重 1、slice 参与者权重 2（同 entity phase）。
     *
     * @return 每 cell 的 owner 参与者下标
     */
    static int[] quotaOwners(final int[] cellSizes, final int participants) {
        final int[] owners = new int[cellSizes.length];
        int total = 0;
        for (final int size : cellSizes) {
            total += size;
        }
        final double weightTotal = 1.0 + 2.0 * (participants - 1);
        final double[] deficit = new double[participants];
        for (int p = 0; p < participants; p++) {
            deficit[p] = total * (p == 0 ? 1.0 : 2.0) / weightTotal;
        }
        for (int i = 0; i < cellSizes.length; i++) {
            int best = 0;
            for (int p = 1; p < participants; p++) {
                if (deficit[p] > deficit[best]) {
                    best = p;
                }
            }
            owners[i] = best;
            deficit[best] -= cellSizes[i];
        }
        return owners;
    }

    static long cellKey(final int blockX, final int blockZ) {
        return ((long) (blockX >> CELL_SHIFT) << 32)
                | ((blockZ >> CELL_SHIFT) & 0xffffffffL);
    }

    static boolean isSerialBlockEntityType(final String type) {
        return type != null && SERIAL_BLOCK_ENTITY_TYPES.contains(type);
    }

    /** 按 cell 分组（cell 内保持输入序），cell 按 size 降序。 */
    private static <I> List<List<I>> groupByCell(final List<I> items,
                                                 final ToLongFunction<I> keyFn) {
        final Map<Long, List<I>> byCell = new LinkedHashMap<>();
        for (final I item : items) {
            byCell.computeIfAbsent(keyFn.applyAsLong(item),
                    k -> new ArrayList<>()).add(item);
        }
        final List<List<I>> cells = new ArrayList<>(byCell.values());
        cells.sort((a, b) -> Integer.compare(b.size(), a.size()));
        return cells;
    }

    // ================= Block entity =================

    /**
     * 并行 tick 本 region 的 block entity。
     *
     * <p>语义对齐原版 {@code tickBlockEntities}：removed 的 ticker
     * 摘除、{@code shouldTickBlocksAt} 为假的跳过但保留、tick 期间
     * 新加的 ticker 进 pending 并在本阶段末合并（本 tick 不 tick）。
     * 串行类型集（{@link #SERIAL_BLOCK_ENTITY_TYPES}）在 worker 提交
     * 前由 tick 线程独占 tick 完（不安装 DeferredEntityOps，结构
     * 变更走原版直达），顺序相对并行集提前——与 entity phase 串行集
     * 同口径。漏斗等库存转移在同 cell 内串行；跨 cell 边界的
     * 漏斗/容器对存在并发转移残余（概率限于 cell 边缘一格，
     * 后果同 entity 跨 cell 交互残余）。</p>
     *
     * @return true 表示已接管（并行或内部串行执行完毕）；false 表示
     *         未接管，调用方走原版 {@code tickBlockEntities()}
     */
    public static boolean tickBlockEntities(final ServerLevel level,
                                            final RegionizedWorldData regionData,
                                            final long regionId) {
        final int threshold = currentThreshold(
                BLOCK_ENTITY_BASE_THRESHOLD, BLOCK_ENTITY_MIN_THRESHOLD);
        if (regionData.mili$blockEntityTickerCount() < threshold
                || ChunkTickDispatcher.stragglerFenceBlocks(regionId, "block-entity")
                || io.papermc.paper.threadedregions.TickRegionScheduler
                        .getCurrentRegion() == null) {
            BELOW_THRESHOLD.increment();
            return false;
        }
        final List<TickingBlockEntity> snapshot =
                regionData.mili$beginBlockEntityTick();
        final List<TickingBlockEntity> removed = new ArrayList<>();
        final List<TickingBlockEntity> serial = new ArrayList<>();
        final List<TickingBlockEntity> parallel = new ArrayList<>();
        boolean merged = false;
        try {
            for (final TickingBlockEntity ticker : snapshot) {
                if (ticker.isRemoved()) {
                    removed.add(ticker);
                } else if (!level.shouldTickBlocksAt(ticker.getPos())) {
                    // 跳过但保留在列表（原版语义）
                } else if (isSerialBlockEntityType(ticker.getType())) {
                    serial.add(ticker);
                } else {
                    parallel.add(ticker);
                }
            }
            final List<List<TickingBlockEntity>> cells = groupByCell(parallel,
                    t -> cellKey(t.getPos().getX(), t.getPos().getZ()));
            if (parallel.size() < threshold || cells.size() < 2) {
                // 分类后可并行部分不足：不 tick 任何 ticker，退回原版
                // 串行路径（removed 摘除与 pending 语义由原版完成）。
                regionData.mili$endBlockEntityTick(List.of(), false);
                merged = true;
                BELOW_THRESHOLD.increment();
                return false;
            }
            BLOCK_ENTITY_PHASES.increment();
            BLOCK_ENTITY_ITEMS.add(parallel.size());
            BLOCK_ENTITY_SERIAL_ITEMS.add(serial.size());
            // 串行集先行独占（worker 未提交）；异常直接上抛，
            // finally 合并 pending，与原版中止语义一致。
            for (final TickingBlockEntity ticker : serial) {
                if (!ticker.isRemoved()) {
                    ticker.tick();
                }
            }
            runCells(regionId, regionData, cells, parallel.size(),
                    BLOCK_ENTITY_MIN_PER_PARTICIPANT, "block-entity-tick",
                    ticker -> {
                        // 阶段内被其它 BE 破坏的 ticker 不再 tick
                        if (!ticker.isRemoved()) {
                            ticker.tick();
                        }
                    });
            return true;
        } finally {
            if (!merged) {
                regionData.mili$endBlockEntityTick(removed, true);
            }
        }
    }

    // ================= Scheduled ticks =================

    /** 收集到的一个到期 scheduled tick（提取序 = DRAIN_ORDER）。 */
    private static final class CollectedTick<T> {
        final BlockPos pos;
        final T type;

        CollectedTick(final BlockPos pos, final T type) {
            this.pos = pos;
            this.type = type;
        }
    }

    /**
     * 并行执行到期 scheduled ticks（block / fluid 各调用一次，
     * block 先于 fluid、两阶段间有 join 屏障，与串行一致）。
     *
     * <p>提取不并行：{@link LevelTicks#tick} 的容器排空、maxTicks
     * 上限与 DRAIN_ORDER（triggerTick→priority→subTickOrder）排序
     * 全部在 tick 线程原样执行，只是 consumer 先收集后执行。
     * 因此 cap 计数、到期集合、顺序保证的范围与原版完全一致：
     * 同 cell 内严格 DRAIN_ORDER，跨 cell 并发（红石/流体跨 cell
     * 边界的同 tick 相对顺序不再保证，与 entity 边界残余同类）。
     * 阶段内新 schedule 的 tick 进容器、下一 tick 执行（原版同样
     * 不在本阶段执行）；{@code schedule} 已 synchronized。</p>
     *
     * <p>与原版的已知差异：收集后执行使 {@code willTickThisTick}
     * 在执行期间对本批剩余 tick 返回 false（原版提取列表未清时
     * 返回 true）；异常时本批剩余 tick 不再执行并重抛（原版同样
     * 中止，但提取列表残留状态不同）。低于阈值时按收集序串行
     * 执行，顺序与原版逐项一致。</p>
     */
    public static <T> void tickScheduled(final ServerLevel level,
                                         final RegionizedWorldData regionData,
                                         final long regionId,
                                         final LevelTicks<T> ticks,
                                         final long time,
                                         final int maxTicks,
                                         final BiConsumer<BlockPos, T> action,
                                         final String label) {
        final List<CollectedTick<T>> collected = new ArrayList<>();
        ticks.tick(time, maxTicks,
                (pos, type) -> collected.add(new CollectedTick<>(pos, type)));
        if (collected.isEmpty()) {
            return;
        }
        final int threshold = currentThreshold(
                SCHEDULED_BASE_THRESHOLD, SCHEDULED_MIN_THRESHOLD);
        if (collected.size() < threshold
                || ChunkTickDispatcher.stragglerFenceBlocks(regionId, label)
                || io.papermc.paper.threadedregions.TickRegionScheduler
                        .getCurrentRegion() == null) {
            BELOW_THRESHOLD.increment();
            for (final CollectedTick<T> tick : collected) {
                action.accept(tick.pos, tick.type);
            }
            return;
        }
        final List<List<CollectedTick<T>>> cells = groupByCell(collected,
                t -> cellKey(t.pos.getX(), t.pos.getZ()));
        if (cells.size() < 2) {
            for (final CollectedTick<T> tick : collected) {
                action.accept(tick.pos, tick.type);
            }
            return;
        }
        SCHEDULED_PHASES.increment();
        SCHEDULED_ITEMS.add(collected.size());
        runCells(regionId, regionData, cells, collected.size(),
                SCHEDULED_MIN_PER_PARTICIPANT, label,
                tick -> action.accept(tick.pos, tick.type));
    }

    // ================= Block events =================

    /**
     * 并行执行 block event 队列（活塞、音符盒、箱盖等）。
     *
     * <p>波次语义：每波原子排空当前队列快照（去重集合语义保留），
     * 按 cell 并行执行，广播包在 join 后按快照序串行 merge 发送；
     * 执行期间新入队的事件（活塞链）形成下一波，同阶段内处理完
     * 直到队列空——与原版 {@code runBlockEvents} 的同 tick 链式
     * 处理一致。{@code shouldTickBlocksAt} 为假（chunk 未
     * ticking-ready）的事件与原版一致：本阶段不执行、阶段末按
     * 原序回队。差异：下一代事件须等本波全部 cell 完成（原版在
     * 父事件后立即执行），相对远处事件的顺序变化；同 cell 内
     * 插入序不变。{@code pushBlockEvent} 已 synchronized。</p>
     *
     * @return true 表示已接管；false 表示未接管，调用方走原版
     *         {@code runBlockEvents()}
     */
    public static boolean runBlockEvents(
            final ServerLevel level,
            final RegionizedWorldData regionData,
            final long regionId,
            final Function<BlockEventData, Boolean> doEvent,
            final Consumer<BlockEventData> broadcast) {
        final int threshold = currentThreshold(
                BLOCK_EVENT_BASE_THRESHOLD, BLOCK_EVENT_MIN_THRESHOLD);
        if (regionData.mili$blockEventCount() < threshold
                || ChunkTickDispatcher.stragglerFenceBlocks(regionId, "block-event")
                || io.papermc.paper.threadedregions.TickRegionScheduler
                        .getCurrentRegion() == null) {
            BELOW_THRESHOLD.increment();
            return false;
        }
        BLOCK_EVENT_PHASES.increment();
        // shouldTickBlocksAt 为假的事件阶段末回队（原版语义），
        // 不能在波次内回队，否则下一波重复排空形成死循环。
        final List<BlockEventData> deferred = new ArrayList<>();
        try {
        while (true) {
            final List<BlockEventData> drained =
                    regionData.mili$drainBlockEvents();
            if (drained.isEmpty()) {
                return true;
            }
            final List<BlockEventData> wave = new ArrayList<>(drained.size());
            for (final BlockEventData event : drained) {
                if (level.shouldTickBlocksAt(event.pos())) {
                    wave.add(event);
                } else {
                    deferred.add(event);
                }
            }
            if (wave.isEmpty()) {
                continue;
            }
            BLOCK_EVENT_ITEMS.add(wave.size());
            final Set<BlockEventData> succeeded =
                    java.util.Collections.newSetFromMap(
                            new java.util.IdentityHashMap<>());
            final List<List<BlockEventData>> cells =
                    groupByCell(wave,
                            e -> cellKey(e.pos().getX(), e.pos().getZ()));
            if (wave.size() < threshold || cells.size() < 2) {
                for (final BlockEventData event : wave) {
                    if (Boolean.TRUE.equals(doEvent.apply(event))) {
                        broadcast.accept(event);
                    }
                }
                continue;
            }
            // succeeded 只在各参与者写自己执行的事件、join 后读；
            // IdentityHashMap 并发写不安全，改同步集（事件量远小于
            // BE/scheduled，临界区只是一次 add）。
            final Set<BlockEventData> succeededSync =
                    java.util.Collections.synchronizedSet(succeeded);
            try {
                runCells(regionId, regionData, cells, wave.size(),
                        BLOCK_EVENT_MIN_PER_PARTICIPANT, "block-event-tick",
                        event -> {
                            if (Boolean.TRUE.equals(doEvent.apply(event))) {
                                succeededSync.add(event);
                            }
                        });
            } finally {
                // merge：广播按快照序串行发送，包序与原版一致；
                // 异常时已成功事件的广播不丢失，未执行事件随异常
                // 中止（原版中止时剩余事件留在队列，差异见类注释）。
                for (final BlockEventData event : wave) {
                    if (succeeded.contains(event)) {
                        broadcast.accept(event);
                    }
                }
            }
        }
        } finally {
            if (!deferred.isEmpty()) {
                regionData.pushBlockEvents(deferred);
            }
        }
    }

    // ================= 并行执行引擎 =================

    /**
     * 按 cell 并行执行：提交 slice 参与者、tick 线程参与者 0 拉取、
     * help-queued join、deferred entity ops 按序号合并 drain。
     * 首个异常在全部结算后重抛。
     */
    private static <I> void runCells(final long regionId,
                                     final RegionizedWorldData regionData,
                                     final List<List<I>> cells,
                                     final int total,
                                     final int minPerParticipant,
                                     final String label,
                                     final Consumer<I> action) {
        final int workers = participants(total, cells.size(),
                minPerParticipant, ChunkTickDispatcher.SLICE_PARALLELISM);
        LAST_PARTICIPANTS.set(workers);
        final int cellCount = cells.size();
        final int[] cellSizes = new int[cellCount];
        for (int i = 0; i < cellCount; i++) {
            cellSizes[i] = cells.get(i).size();
        }
        final int[] owners = quotaOwners(cellSizes, workers);
        final AtomicIntegerArray claimed = new AtomicIntegerArray(cellCount);
        final int[] scan = new int[workers];
        final AtomicInteger sliceStarted = new AtomicInteger();
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final AtomicLong phaseSequence = new AtomicLong();

        @SuppressWarnings("unchecked")
        final List<Runnable>[] deferredQueues = new List[workers];
        for (int i = 0; i < workers; i++) {
            deferredQueues[i] = new ArrayList<>();
        }

        final var region = io.papermc.paper.threadedregions.TickRegionScheduler
                .getCurrentRegion();
        final Thread submitter = Thread.currentThread();
        final CountDownLatch latch = new CountDownLatch(workers - 1);
        final boolean[] submitted = new boolean[workers];
        submitted[0] = true;
        try {
            for (int i = 1; i < workers; i++) {
                final int participant = i;
                final Runnable task = () -> {
                    final Thread cur = Thread.currentThread();
                    final boolean installContext = cur != submitter;
                    final var prevRegion = installContext
                            && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w0
                            ? w0.currentTickingRegion : null;
                    final var prevData = installContext
                            && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w1
                            ? w1.currentTickingWorldRegionizedData : null;
                    final RegionizedWorldData prevRegionData =
                            RegionDataThreadLocal.getCurrent();
                    final List<Runnable> prevQueue = DeferredEntityOps.QUEUE.get();
                    final Set<Object> prevPending =
                            DeferredEntityOps.PENDING_ADDS.get();
                    final AtomicLong prevSequence =
                            DeferredEntityOps.installSequenceSource(phaseSequence);
                    Boolean prevWorker = null;
                    boolean workerEntered = false;
                    try {
                        if (installContext
                                && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                            worker.currentTickingRegion = region;
                            worker.currentTickingWorldRegionizedData = regionData;
                            worker.setRegionOwnership(regionId,
                                    Math.max(1L, region.getData().getCurrentTick()));
                        }
                        RegionDataThreadLocal.setCurrent(regionData);
                        prevWorker = DeferredEntityOps.enterParallelWorker(installContext);
                        workerEntered = true;
                        DeferredEntityOps.QUEUE.set(deferredQueues[participant]);
                        DeferredEntityOps.PENDING_ADDS.set(
                                java.util.Collections.newSetFromMap(
                                        new java.util.IdentityHashMap<>()));
                        sliceStarted.incrementAndGet();
                        pullCells(cells, owners, claimed, scan, sliceStarted,
                                participant, workers, label, regionId,
                                firstError, action);
                    } catch (Throwable t) {
                        recordError(firstError, label, regionId, participant, t);
                    } finally {
                        try {
                            DeferredEntityOps.restore(prevQueue);
                            if (workerEntered) {
                                DeferredEntityOps.exitParallelWorker(prevWorker);
                            }
                            DeferredEntityOps.restorePendingAdds(prevPending);
                            DeferredEntityOps.restoreSequenceSource(prevSequence);
                            RegionDataThreadLocal.setCurrent(prevRegionData);
                            if (installContext
                                    && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                if (prevRegion != null) {
                                    worker.setRegionOwnership(prevRegion.id,
                                            Math.max(1L, prevRegion.getData()
                                                    .getCurrentTick()));
                                } else {
                                    worker.clearRegionOwnership();
                                }
                                worker.currentTickingRegion = prevRegion;
                                worker.currentTickingWorldRegionizedData = prevData;
                            }
                        } finally {
                            latch.countDown();
                        }
                    }
                };
                submitted[i] = true;
                try {
                    ChunkTickDispatcher.executeSliceHelpable(regionId, task);
                } catch (RejectedExecutionException rejected) {
                    LOGGER.error("[BlockPhaseTick] {} slice submission rejected "
                            + "in region #{}; running inline", label, regionId, rejected);
                    task.run();
                }
            }
            // tick 线程参与者 0：同样安装 deferred 队列
            final List<Runnable> prevQueue = DeferredEntityOps.QUEUE.get();
            final Set<Object> prevPending = DeferredEntityOps.PENDING_ADDS.get();
            final AtomicLong prevSequence =
                    DeferredEntityOps.installSequenceSource(phaseSequence);
            try {
                DeferredEntityOps.QUEUE.set(deferredQueues[0]);
                DeferredEntityOps.PENDING_ADDS.set(
                        java.util.Collections.newSetFromMap(
                                new java.util.IdentityHashMap<>()));
                pullCells(cells, owners, claimed, scan, sliceStarted,
                        0, workers, label, regionId, firstError, action);
            } finally {
                DeferredEntityOps.restore(prevQueue);
                DeferredEntityOps.restorePendingAdds(prevPending);
                DeferredEntityOps.restoreSequenceSource(prevSequence);
            }
        } finally {
            for (int i = 1; i < workers; i++) {
                if (!submitted[i]) {
                    latch.countDown();
                }
            }
            ChunkTickDispatcher.awaitWorkersHelpQueued(latch, label, regionId);
            final int deferredErrors = DeferredEntityOps.drainMerged(
                    deferredQueues,
                    t -> LOGGER.error("[BlockPhaseTick] deferred entity op "
                            + "failed in {} region #{}", label, regionId, t));
            if (deferredErrors > 0) {
                PHASE_ERRORS.add(deferredErrors);
                LOGGER.error("[BlockPhaseTick] {} deferred entity op error(s) "
                        + "in {} region #{}", deferredErrors, label, regionId);
            }
        }
        final Throwable error = firstError.get();
        if (error != null) {
            PHASE_ERRORS.increment();
            if (error instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (error instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(
                    "Parallel " + label + " failed in region #" + regionId, error);
        }
    }

    private static <I> void pullCells(final List<List<I>> cells,
                                      final int[] owners,
                                      final AtomicIntegerArray claimed,
                                      final int[] scan,
                                      final AtomicInteger sliceStarted,
                                      final int participant,
                                      final int workers,
                                      final String label,
                                      final long regionId,
                                      final AtomicReference<Throwable> firstError,
                                      final Consumer<I> action) {
        boolean ownOnly = true;
        while (firstError.get() == null) {
            int cellIndex = claimNextCell(cells.size(), owners, claimed, scan,
                    participant, ownOnly);
            if (cellIndex < 0 && ownOnly) {
                // 配额拉完转偷取；tick 参与者须等 slice 参与者全部
                // 开始，否则保留其份额直接返回进 help/await。
                if (participant == 0 && sliceStarted.get() < workers - 1) {
                    return;
                }
                ownOnly = false;
                cellIndex = claimNextCell(cells.size(), owners, claimed, scan,
                        participant, false);
            }
            if (cellIndex < 0) {
                return;
            }
            for (final I item : cells.get(cellIndex)) {
                if (firstError.get() != null) {
                    return;
                }
                try {
                    action.accept(item);
                } catch (Throwable t) {
                    recordError(firstError, label, regionId, participant, t);
                    return;
                }
            }
        }
    }

    private static int claimNextCell(final int cellCount,
                                     final int[] owners,
                                     final AtomicIntegerArray claimed,
                                     final int[] scan,
                                     final int participant,
                                     final boolean ownOnly) {
        int cursor = scan[participant];
        for (int tried = 0; tried < cellCount; tried++) {
            final int index = cursor % cellCount;
            cursor++;
            if (ownOnly && owners[index] != participant) {
                continue;
            }
            if (claimed.compareAndSet(index, 0, 1)) {
                scan[participant] = cursor;
                return index;
            }
        }
        scan[participant] = cursor;
        return -1;
    }

    private static void recordError(
            final AtomicReference<Throwable> firstError,
            final String label, final long regionId,
            final int participant, final Throwable t) {
        if (firstError.compareAndSet(null, t)) {
            LOGGER.error("[BlockPhaseTick] parallel {} failed in region #{} "
                    + "participant {}", label, regionId, participant, t);
        }
    }
}
