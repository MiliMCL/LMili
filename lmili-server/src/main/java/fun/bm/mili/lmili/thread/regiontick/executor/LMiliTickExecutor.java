package fun.bm.mili.lmili.thread.regiontick.executor;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.optimizations.ChunkTickFrontierGuardConfig;
import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.lmili.thread.regiontick.RegionTickExecutor;
import fun.bm.mili.lmili.thread.regiontick.RegionTickSlice;
import fun.bm.mili.lmili.thread.regiontick.RegionTickWorker;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

/**
 * LMili Tick 执行器 —— 使用 LMili API 实现 chunk tick 执行。
 *
 * <p><b>设计目标</b>：替代 Folia 的 tick 执行器，使用 LMili 统一调度 API
 * 实现高效、安全的 chunk tick 执行。
 *
 * <h3>核心功能</h3>
 * <ul>
 *   <li>Slice -based tick 执行：将 chunk 分组执行，便于时间预算控制</li>
 *   <li>异常隔离：单个 chunk tick 失败不影响同 slice 其他 chunk</li>
 *   <li>性能监控：记录每个 slice 和 chunk 的执行时间</li>
 *   <li>Tick speed 控制：支持动态调整 tick 速率</li>
 * </ul>
 *
 * <h3>性能目标</h3>
 * <ul>
 *   <li>单 chunk tick P99 < 5ms</li>
 *   <li>单 slice tick（16 chunks）P99 < 45ms</li>
 *   <li>异常隔离：单个 chunk OOM 不影响同 slice</li>
 * </ul>
 *
 * @since 2.0.0
 */
public final class LMiliTickExecutor implements RegionTickExecutor {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 慢 chunk  tick 阈值（毫秒） */
    private static final long SLOW_CHUNK_TICK_MS = 10;

    /** 严重慢 chunk tick 阈值（毫秒） */
    private static final long SEVERE_SLOW_CHUNK_TICK_MS = 50;

    /** 单 slice 时间预算（毫秒） */
    private static final long SLICE_TIME_BUDGET_MS = 45;

    /** 单 slice 严重超时阈值（毫秒） */
    private static final long SLICE_SEVERE_TIMEOUT_MS = 100;

    /** LMili 系统所有者 ID（用于获取系统调度器） */
    private static final fun.bm.mili.lmili.api.identity.PluginId SYSTEM_OWNER =
            fun.bm.mili.lmili.api.LMili.SYSTEM_OWNER_ID;

    // Mili start - fix: chunk tick 同步约束不允许启用中断敏感
    // watchdog（中断目标是执行任务的 worker 本身，慢 chunk 会把
    // worker interrupt 并污染后续任务；且每次调用新建平台线程 +
    // 全 JVM 栈快照）。仅保留测量+报告，整 tick 卡死由
    // ChunkTickDispatcher 超时兜底。
    // Mili start - perf: SyncTaskExecutor 包装从 per-chunk 降为 per-slice（见 executeSlice），
    // 约束超时对应 slice 预算而非单 chunk；仍经统一调度准入，不绕过 SchedulerGuard 语义。
    private static final fun.bm.mili.api.SyncTaskConstraints SLICE_TICK_CONSTRAINTS =
            fun.bm.mili.api.SyncTaskConstraints.builder()
                    .timeout(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .allowNestedSync(false)
                    .allowBukkitApi(true)
                    .allowNmsAccess(false)
                    .interruptSensitive(false)
                    .description("chunk-tick-slice")
                    .build();
    // Mili end

    /**
     * 历史字段：随机刻速度已改取 gamerule randomTickSpeed（review-8），
     * 本字段仅保留 get/set API 兼容，不再影响 tick 行为。
     */
    private volatile int tickSpeed;
    private volatile long slowChunkTickMs = SLOW_CHUNK_TICK_MS;
    private volatile long sliceTimeBudgetMs = SLICE_TIME_BUDGET_MS;

    /** 统计指标 */
    private final java.util.concurrent.atomic.AtomicLong totalSlicesExecuted =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalChunksExecuted =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalSlowChunks =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong totalSliceTimeouts =
            new java.util.concurrent.atomic.AtomicLong();

    /** frontier 守卫：因邻居未加载而跳过的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalFrontierSkips =
            new java.util.concurrent.atomic.AtomicLong();
    /** frontier 守卫的说明性输出节流时间戳（每 30s 至多一次 info）。 */
    private final java.util.concurrent.atomic.AtomicLong lastFrontierInfoNs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long FRONTIER_INFO_INTERVAL_NS = 30_000_000_000L;
    /** slice 预算中断：因超出预算而提前停止的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalBudgetStops =
            new java.util.concurrent.atomic.AtomicLong();
    /** Mili fix(review-7): 非 owner 跳过的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalOwnershipSkips =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastOwnershipSkipLogNs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    /** Mili fix(review2-12): SyncTask 准入失败降级直调计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalSyncTaskFallbacks =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * Mili fix(review2-11): slice 预算截断轮转偏移（region -> 下次起始
     * 下标）。旧实现每 tick 从 slice 头开始、预算截断永远砍尾部，
     * 尾部 chunk 随机刻长期饿死；现在截断点成为下次起点，环形推进。
     */
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.atomic.AtomicInteger>
            sliceStartOffsets = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long OWNERSHIP_SKIP_LOG_INTERVAL_NS = 30_000_000_000L;
    // Mili end

    /** 不触发加载的区块存在性查询（仅供 {@link #neighborsLoaded} 使用，便于单测替换实现）。 */
    @FunctionalInterface
    interface ChunkLookup {
        boolean isLoaded(int chunkX, int chunkZ);
    }

    /**
     * 创建 LMili Tick 执行器。
     */
    public LMiliTickExecutor() {
        this.tickSpeed = 3;
    }

    /**
     * 创建 LMili Tick 执行器（指定 tick speed）。
     *
     * @param tickSpeed tick 速率
     */
    public LMiliTickExecutor(final int tickSpeed) {
        this.tickSpeed = Math.max(0, tickSpeed);
    }

    @Override
    public void executeSlice(@NotNull RegionTickWorker worker,
                             @NotNull RegionTickSlice slice,
                             @NotNull RegionTickContext context) {
        // Mili start - perf: 原实现每 chunk 一层 SyncTaskExecutor.execute（lambda +
        // ActiveSyncTask + 全局 CHM put/remove + 3 个 ThreadLocal + 结果对象），
        // 8,820 chunk/tick 时约 50k 对象/tick 的纯记账开销。包装降为 per-slice：
        // 统一调度准入/审计/嵌套检测语义不变，单 chunk 慢检测由 slice 内计时保留。
        final java.util.concurrent.atomic.AtomicBoolean ran =
                new java.util.concurrent.atomic.AtomicBoolean();
        fun.bm.mili.api.SyncTaskResult<Void> result = fun.bm.mili.api.SyncTaskExecutor.getInstance().execute(
                SYSTEM_OWNER,
                () -> {
                    ran.set(true);
                    executeSliceInner(worker, slice, context);
                    return null;
                },
                SLICE_TICK_CONSTRAINTS
        );
        if (result.isFailure()) {
            if (!ran.get()) {
                // Mili fix(review2-12): SyncTask 准入失败（嵌套/过载
                // 拒绝，任务体根本没跑）降级直调 —— 旧实现只打 warn，
                // 整 slice 随机刻静默丢失且 claim 已结清。直调仍在
                // 当前 region tick 线程/已安装上下文的 worker 上，
                // 所有权语义不变；已运行后失败/超时不重跑（防双 tick）。
                totalSyncTaskFallbacks.incrementAndGet();
                LOGGER.warn("[LMiliTickExecutor] SyncTask admission failed in region #{} "
                                + "({}); running slice directly",
                        context.regionId, result.failureReason());
                executeSliceInner(worker, slice, context);
            } else {
                // Mili fix(review-5): slice 失败/超时不得只打 debug 静默丢弃。
                LOGGER.warn("[LMiliTickExecutor] Slice tick {} in region #{}: {}",
                        result.isTimeout() ? "timed out" : "failed",
                        context.regionId, result.failureReason());
                fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                        .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                result.isTimeout() ? "sync-task timeout" : "sync-task failure",
                                slice.size());
            }
        }
        // Mili end
    }

    private void executeSliceInner(@NotNull RegionTickWorker worker,
                                   @NotNull RegionTickSlice slice,
                                   @NotNull RegionTickContext context) {
        int sliceSize = slice.size();
        if (sliceSize == 0) return;

        ServerLevel level = getServerLevel(context);
        if (level == null) {
            LOGGER.warn("[LMiliTickExecutor] Region #{} has no ServerLevel", context.regionId);
            // Mili fix(review2-2): not-run 不结清 claim，下一 tick 补跑。
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                            "no ServerLevel", sliceSize);
            return;
        }

        long sliceStart = System.nanoTime();
        int chunksExecuted = 0;
        // Mili start - fix(perf/review-8): 随机刻速度取 gamerule
        // RANDOM_TICK_SPEED（默认 3），与原版 iterateTickingChunksFaster
        // 完全一致。行为变化说明：旧版误传 tickRateManager.tickrate()
        // （默认 20），随机刻量为原版约 6.7 倍（作物/树叶腐烂/冰雪等
        // 显著快于原版）；本字段 tickSpeed/setTickSpeed 自此不再影响
        // 随机刻，仅保留 API 兼容。/gamerule randomTickSpeed 现在对
        // DAG 路径与原版兜底路径同等生效。per-slice 读取一次，避免
        // per-chunk gamerule 查询。
        final int randomTickSpeed = Math.max(0,
                level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED));
        // Mili end
        // perf: random-tick index cursor fetched once per slice on
        // this executing thread and passed per chunk (spark
        // 2026-12-29: cursor() ~37s self across tick+slice at
        // 50 bots when fetched per chunk). Thread-confined: this
        // slice runs start-to-finish on the calling thread.
        final fun.bm.mili.lmili.thread.regiontick.RandomTickIndexSource.State randomCursor =
                randomTickSpeed > 0
                        ? fun.bm.mili.lmili.thread.regiontick.RandomTickIndexSource.cursor()
                        : null;

        // Mili fix(review-7): 逐 chunk 验证 tick 线程所有权。旧实现只验
        // slice 首 chunk 就把 ownershipVerified=true 传给整 slice：slice
        // 是 entityTickingChunks 列表的连续段而非空间连续段，无法证明
        // 其余 chunk 同属本 region，region 边界迁移/列表陈旧时会对非
        // owner chunk 整段放行 tick。非 owner chunk 跳过本轮（不整段
        // 放行、也不整段放弃），其随机刻由真正 owner 的 region 执行。
        // Mili fix(review2-11): 起始偏移轮转。预算截断点记录为下次
        // 起点并环形推进，尾部 chunk 不再每 tick 被截断饿死。
        // perf(tail): pull-range slice 不用偏移轮转 —— range 由共享
        // cursor 按序认领，预算截断时未认领 range 记 partial 走原版
        // 补跑，与固定 slice 的截断语义一致；尾部饿死由补跑兜底。
        final boolean pull = slice.isPullSlice();
        final java.util.concurrent.atomic.AtomicInteger offsetRef = pull ? null
                : sliceStartOffsets.computeIfAbsent(context.regionId,
                        k -> new java.util.concurrent.atomic.AtomicInteger());
        final int startOffset = pull ? 0 : Math.floorMod(offsetRef.get(), sliceSize);
        // perf round3/5/6: frontier membership bitset over the slice
        // bounding box (pull slice: the generation's full chunk set,
        // so a neighbour in another executor's range is still a grid
        // hit -- it is loaded by construction either way). Scattered
        // slices keep the hash set. The neighbour lookup object is
        // built once per slice (was a capturing lambda per chunk) and
        // its presence memo map is allocated lazily on the first
        // frontier miss (dense interior slices never need it).
        // perf: only build the frontier membership structure when
        // the guard is on (it was built unconditionally, two full
        // scans of the slice array plus a bitset allocation per
        // executor per region tick), and hoist the chunk source
        // out of the per-chunk loop below.
        final boolean frontierGuard = ChunkTickFrontierGuardConfig.frontierGuardEnabled;
        final SliceGrid sliceGrid = frontierGuard ? SliceGrid.of(slice, sliceSize) : null;
        final it.unimi.dsi.fastutil.longs.LongOpenHashSet sliceChunks =
                !frontierGuard || sliceGrid != null ? null
                        : new it.unimi.dsi.fastutil.longs.LongOpenHashSet(sliceSize);
        if (sliceChunks != null) {
            for (int j = 0; j < sliceSize; j++) {
                sliceChunks.add(slice.getChunkPos(j));
            }
        }
        final FrontierLookup frontierLookup =
                new FrontierLookup(level, sliceGrid, sliceChunks);
        final net.minecraft.server.level.ServerChunkCache chunkSource =
                level.getChunkSource();
        // perf: slice-local ownership verdict cache. Ownership is a
        // property of the region section for the duration of one tick
        // (merge/split happens between ticks; same assumption as
        // ownsChunkMemoised's tick-stamped memo), and this executor
        // runs on one thread in one region/world for the whole slice,
        // so caching the last section's verdict locally is the same
        // semantics without per-chunk getCurrentRegion()/shift/hash
        // calls. A miss still goes through ownsChunkMemoised in full.
        final int sectionShift =
                io.papermc.paper.threadedregions.TickRegions.getRegionChunkShift();
        long lastSectionKey = Long.MIN_VALUE;
        boolean lastSectionOwned = false;
        // perf: skip counters accumulate locally and flush once --
        // per-skip AtomicLong increments contend across regions, and
        // the throttled log helpers pay a nanoTime per call, so they
        // are only invoked on the first / every 1024th skip.
        long ownershipSkips = 0L;
        long frontierSkips = 0L;
        int visited = 0;
        int chunkFailures = 0;
        boolean interruptedSlice = false;
        // Segment iteration: pull mode claims [from,to) ranges from
        // the shared cursor; fixed mode walks [startOffset,size) then
        // [0,startOffset). No per-chunk modulo either way.
        int segFrom;
        int segTo;
        int segPhase = 0;
        if (pull) {
            segFrom = slice.claimPullRange();
            segTo = segFrom < 0 ? segFrom
                    : Math.min(segFrom + slice.pullRangeSize(), sliceSize);
        } else {
            segFrom = startOffset;
            segTo = sliceSize;
        }
        int i = segFrom;
        while (true) {
            if (i >= segTo) {
                // Advance to the next segment / claimed range. At the
                // loop head so skip-continue paths cannot bypass it.
                if (pull) {
                    segFrom = slice.claimPullRange();
                    if (segFrom < 0) {
                        break;
                    }
                    segTo = Math.min(segFrom + slice.pullRangeSize(), sliceSize);
                    i = segFrom;
                } else if (segPhase == 0 && startOffset > 0) {
                    segPhase = 1;
                    segFrom = 0;
                    segTo = startOffset;
                    i = 0;
                } else {
                    break;
                }
            }
            // Mili start - fix(perf): slice 预算真的「中断」而不只是告警。
            // 原来超预算只打日志，慢 slice（常见于卡在区块加载）会把整个 region tick 拖长；
            // 现在超出即跳出，剩余 chunk 留到下一 tick（随机刻延迟 ≤1 tick）。
            // 至少执行 1 个 chunk，避免低预算配置下完全饿死。
            if (visited > 0 && (visited & 63) == 0 && ChunkTickFrontierGuardConfig.sliceBudgetStopEnabled) {
                long elapsedMs = (System.nanoTime() - sliceStart) / 1_000_000;
                if (elapsedMs >= sliceTimeBudgetMs) {
                    totalBudgetStops.addAndGet(sliceSize - visited);
                    // review2-11: 下次从截断点继续（环形），尾部不饿死。
                    if (offsetRef != null) {
                        offsetRef.set(i);
                    }
                    // review2-2: 预算截断是 partial，claim 不结清。
                    fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                            .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                    "slice budget stop", sliceSize - visited);
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[LMiliTickExecutor] Region #{} slice budget {}ms reached after {}ms, deferring {}/{} chunks",
                                context.regionId, sliceTimeBudgetMs, elapsedMs, sliceSize - visited, sliceSize);
                    }
                    interruptedSlice = true;
                    break;
                }
            }
            // Mili end
            visited++;

            // perf round3: slow-chunk timing sampled every 64 chunks
            // (batch elapsed attributed to the batch); per-chunk
            // nanoTime x2 was measurable at 22k chunks/tick.
            long chunkStart = (visited & 63) == 1 ? System.nanoTime() : 0L;
            int chunkX = 0;
            int chunkZ = 0;
            try {
                // Mili fix(review2-12): per-chunk 守卫（所有权/frontier/
                // 取 chunk）移入 try —— 旧实现守卫异常穿透整 slice，
                // 后续 chunk 全部丢失且无 partial 记录。
                long chunkPosLong = slice.getChunkPos(i);
                chunkX = net.minecraft.world.level.ChunkPos.getX(chunkPosLong);
                chunkZ = net.minecraft.world.level.ChunkPos.getZ(chunkPosLong);
                // Mili start - fix(review): 属主判定口径与统一判定一致
                // （ownsChunkMemoised 内含 region id + world identity +
                // region tick 世代戳）；本地只缓存上一 section 的
                // verdict，键为 Folia 实际 region 尺寸的 section 坐标
                // （gridExponent 默认 3 => 8 chunk），跨区必 miss 重查。
                final long sectionKey = ((long) (chunkX >> sectionShift) << 32)
                        | ((chunkZ >> sectionShift) & 0xffffffffL);
                final boolean ownershipVerified;
                if (sectionKey == lastSectionKey) {
                    ownershipVerified = lastSectionOwned;
                } else {
                    ownershipVerified =
                            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                                    .ownsChunkMemoised(level, chunkX, chunkZ);
                    lastSectionKey = sectionKey;
                    lastSectionOwned = ownershipVerified;
                }
                // Mili end
                if (!ownershipVerified) {
                    ownershipSkips++;
                    if (ownershipSkips == 1L || (ownershipSkips & 1023L) == 0L) {
                        logOwnershipSkipThrottled(context, chunkX, chunkZ);
                    }
                    i++;
                    continue;
                }
                LevelChunk chunk = chunkSource.getChunk(chunkX, chunkZ, false);
                if (chunk == null) {
                    i++;
                    continue;
                }

                            // Mili start - fix(perf): frontier 守卫 —— 邻居未 FULL 加载时跳过该 chunk 的随机刻，
                // 避免 SpreadingSnowyBlock 等方块行为经 getBlockState→syncLoad 在区域线程上同步加载区块。
                if (frontierGuard
                        && !(sliceGrid != null && sliceGrid.allNeighborsInGrid(chunkX, chunkZ))
                        && !neighborsLoaded(frontierLookup, chunkX, chunkZ,
                                ChunkTickFrontierGuardConfig.frontierGuardCheckDiagonal)) {
                    frontierSkips++;
                    if (frontierSkips == 1L || (frontierSkips & 1023L) == 0L) {
                        logFrontierSkipThrottled(context, chunkX, chunkZ);
                    }
                    i++;
                    continue;
                }
                // Mili end

                // 执行 chunk tick
                tickChunk(worker, chunk, level, context, randomTickSpeed, ownershipVerified, randomCursor);
                chunksExecuted++;
            } catch (OutOfMemoryError oom) {
                // Mili fix(review2-18): OOM 中断 slice。旧实现逐 chunk
                // 继续 + System.gc()，在内存压力下继续分配放大问题；
                // 现在立即停 slice，剩余 chunk 记 partial 下 tick 补跑，
                // 起始偏移推进到下一 chunk 防同一位置反复 OOM 饿死尾部。
                LOGGER.error("[LMiliTickExecutor] OOM ticking chunk [{}, {}] in region #{}; "
                                + "interrupting slice ({}/{} visited)",
                        chunkX, chunkZ, context.regionId, visited, sliceSize, oom);
                chunkFailures++;
                if (offsetRef != null) {
                    offsetRef.set((i + 1) % sliceSize);
                }
                fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                        .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                "OOM", sliceSize - visited + 1);
                interruptedSlice = true;
                break;
            } catch (Throwable t) {
                LOGGER.error("[LMiliTickExecutor] Error ticking chunk [{}, {}] in region #{}",
                        chunkX, chunkZ, context.regionId, t);
                chunkFailures++;
            } finally {
                long chunkElapsedMs = chunkStart == 0L ? 0L
                        : (System.nanoTime() - chunkStart) / 1_000_000;
                if (chunkElapsedMs > slowChunkTickMs) {
                    totalSlowChunks.incrementAndGet();
                    if (chunkElapsedMs > SEVERE_SLOW_CHUNK_TICK_MS) {
                        LOGGER.warn("[LMiliTickExecutor] SEVERE slow chunk tick [{}, {}] in region #{} took {}ms",
                                chunkX, chunkZ, context.regionId, chunkElapsedMs);
                    } else if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[LMiliTickExecutor] Slow chunk tick [{}, {}] in region #{} took {}ms",
                                chunkX, chunkZ, context.regionId, chunkElapsedMs);
                    }
                }
            }
            i++;
        }
        if (!interruptedSlice && offsetRef != null) {
            // 完整走完一圈：偏移归零，下一 tick 回到自然顺序。
            offsetRef.set(0);
        }
        if (chunkFailures > 0 && !interruptedSlice) {
            // review2-2: 单 chunk 异常是 partial，claim 不结清。
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                            "chunk errors", chunkFailures);
        }
        if (ownershipSkips > 0L) {
            totalOwnershipSkips.addAndGet(ownershipSkips);
        }
        if (frontierSkips > 0L) {
            totalFrontierSkips.addAndGet(frontierSkips);
        }
        // Pull mode: report the actually-pulled share so the adaptive
        // slicer learns from real work, not the nominal partition.
        slice.setExecutedChunks(chunksExecuted);

        // slice 级统计
        long sliceElapsedMs = (System.nanoTime() - sliceStart) / 1_000_000;
        totalSlicesExecuted.incrementAndGet();
        totalChunksExecuted.addAndGet(chunksExecuted);

        if (sliceElapsedMs > sliceTimeBudgetMs) {
            totalSliceTimeouts.incrementAndGet();
            if (sliceElapsedMs > SLICE_SEVERE_TIMEOUT_MS) {
                LOGGER.warn("[LMiliTickExecutor] SEVERE slice timeout region #{} took {}ms (budget {}ms), chunks: {}/{}",
                        context.regionId, sliceElapsedMs, sliceTimeBudgetMs, chunksExecuted, sliceSize);
            } else if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[LMiliTickExecutor] Slice timeout region #{} took {}ms (budget {}ms), chunks: {}/{}",
                        context.regionId, sliceElapsedMs, sliceTimeBudgetMs, chunksExecuted, sliceSize);
            }
        } else if (LOGGER.isTraceEnabled()) {
            LOGGER.trace("[LMiliTickExecutor] Region #{} slice took {}ms, chunks: {}/{}",
                    context.regionId, sliceElapsedMs, chunksExecuted, sliceSize);
        }
    }

    // Mili start - fix(perf): frontier 守卫 —— 3×3 邻居（默认含对角）必须全部 FULL 加载，
    // 否则该 chunk 本 tick 的随机刻可能经 getBlockState 触发同步区块加载，把区域线程
    // 阻塞在 chunk 系统上（mspt 尖峰 / 连续慢 tick → 任务隔离 → TPS 掉落）。
    static boolean neighborsLoaded(final ChunkLookup lookup,
                                   final int chunkX,
                                   final int chunkZ,
                                   final boolean checkDiagonal) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (!checkDiagonal && Math.abs(dx) + Math.abs(dz) == 2) {
                    continue;
                }
                if (!lookup.isLoaded(chunkX + dx, chunkZ + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    // perf round6: slice membership as a bitset over the slice
    // bounding box (see executeSliceInner). Null when the box is too
    // sparse for a grid to be worthwhile.
    private static final class SliceGrid {
        private final int minX;
        private final int minZ;
        private final int width;
        private final int height;
        private final long[] bits;
        // Eroded membership: bit set iff all 8 neighbours are in
        // the grid (hence loaded by construction). Computed once
        // per slice with word-level shifted ANDs (spark
        // 2026-12-30, 3d724b78, 50/100 bots: neighborsLoaded
        // ~12.5/16.2s inclusive across tick+slice -- 8 grid
        // contains() probes, each bounds + index multiply + bit
        // test, for every chunk of every slice, although interior
        // chunks of a dense slice always pass). One bit test
        // replaces the 8 probes for interior chunks; boundary /
        // hole chunks fall back to the exact neighboursLoaded
        // path (neighbours outside the slice may still be
        // loaded), so the guard semantics are unchanged. The
        // 8-neighbour erosion also covers the 4-neighbour
        // (checkDiagonal=false) configuration.
        private long[] interiorBits;

        private SliceGrid(final int minX, final int minZ, final int width, final int height) {
            this.minX = minX;
            this.minZ = minZ;
            this.width = width;
            this.height = height;
            this.bits = new long[(int) (((long) width * height + 63) >>> 6)];
        }

        static @org.jetbrains.annotations.Nullable SliceGrid of(
                final RegionTickSlice slice, final int sliceSize) {
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            for (int j = 0; j < sliceSize; j++) {
                final long pos = slice.getChunkPos(j);
                final int x = net.minecraft.world.level.ChunkPos.getX(pos);
                final int z = net.minecraft.world.level.ChunkPos.getZ(pos);
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;
            }
            final long width = (long) maxX - minX + 1;
            final long height = (long) maxZ - minZ + 1;
            final long area = width * height;
            // Grid only when reasonably dense and bounded (<= 32 KiB of
            // bits); scattered slices keep the hash set.
            if (area > 262_144L || area > (long) sliceSize * 8 + 4096) {
                return null;
            }
            final SliceGrid grid = new SliceGrid(minX, minZ, (int) width, (int) height);
            for (int j = 0; j < sliceSize; j++) {
                final long pos = slice.getChunkPos(j);
                final int x = net.minecraft.world.level.ChunkPos.getX(pos) - minX;
                final int z = net.minecraft.world.level.ChunkPos.getZ(pos) - minZ;
                final int idx = z * grid.width + x;
                grid.bits[idx >>> 6] |= 1L << (idx & 63);
            }
            grid.interiorBits = grid.erode();
            return grid;
        }

        // interior[i] = AND over the 8 neighbour offsets of
        // bits[i + offset], then boundary rows/columns cleared
        // (a shifted read across a row edge would otherwise alias
        // the previous/next row's far cell as a neighbour).
        private long[] erode() {
            final long[] interior = this.bits.clone();
            final int w = this.width;
            final int[] offsets = {-w - 1, -w, -w + 1, -1, 1, w - 1, w, w + 1};
            for (final int offset : offsets) {
                final int wordShift = Math.abs(offset) >>> 6;
                final int bitShift = Math.abs(offset) & 63;
                for (int i = 0; i < interior.length; i++) {
                    long shifted;
                    if (offset >= 0) {
                        final int src = i + wordShift;
                        shifted = src < this.bits.length ? this.bits[src] >>> bitShift : 0L;
                        if (bitShift != 0 && src + 1 < this.bits.length) {
                            shifted |= this.bits[src + 1] << (64 - bitShift);
                        }
                    } else {
                        final int src = i - wordShift;
                        shifted = src >= 0 ? this.bits[src] << bitShift : 0L;
                        if (bitShift != 0 && src - 1 >= 0) {
                            shifted |= this.bits[src - 1] >>> (64 - bitShift);
                        }
                    }
                    interior[i] &= shifted;
                }
            }
            // Clear first/last row and first/last column.
            for (int idx = 0; idx < w; idx++) {
                interior[idx >>> 6] &= ~(1L << (idx & 63));
                final int lastRowIdx = (this.height - 1) * w + idx;
                interior[lastRowIdx >>> 6] &= ~(1L << (lastRowIdx & 63));
            }
            for (int z = 1; z < this.height - 1; z++) {
                final int firstColIdx = z * w;
                interior[firstColIdx >>> 6] &= ~(1L << (firstColIdx & 63));
                final int lastColIdx = z * w + w - 1;
                interior[lastColIdx >>> 6] &= ~(1L << (lastColIdx & 63));
            }
            return interior;
        }

        boolean allNeighborsInGrid(final int chunkX, final int chunkZ) {
            final int x = chunkX - this.minX;
            final int z = chunkZ - this.minZ;
            if (x < 0 || x >= this.width || z < 0 || z >= this.height) {
                return false;
            }
            final int idx = z * this.width + x;
            return (this.interiorBits[idx >>> 6] & (1L << (idx & 63))) != 0;
        }

        boolean contains(final int chunkX, final int chunkZ) {
            final int x = chunkX - this.minX;
            final int z = chunkZ - this.minZ;
            if (x < 0 || x >= this.width || z < 0 || z >= this.height) {
                return false;
            }
            final int idx = z * this.width + x;
            return (this.bits[idx >>> 6] & (1L << (idx & 63))) != 0;
        }
    }

    /**
     * Slice-local frontier neighbour lookup: grid/hash membership
     * first (neighbour in this slice's chunk set is loaded by
     * construction), then a lazily-allocated presence memo for
     * frontier neighbours outside the set. One instance per slice
     * execution replaces the previous capturing lambda allocated per
     * chunk; the memo map itself is only allocated on first miss.
     */
    private static final class FrontierLookup implements ChunkLookup {
        private final ServerLevel level;
        private final @org.jetbrains.annotations.Nullable SliceGrid sliceGrid;
        private final @org.jetbrains.annotations.Nullable it.unimi.dsi.fastutil.longs.LongOpenHashSet sliceChunks;
        private it.unimi.dsi.fastutil.longs.@org.jetbrains.annotations.Nullable Long2BooleanOpenHashMap presence;

        FrontierLookup(final ServerLevel level,
                       final @org.jetbrains.annotations.Nullable SliceGrid sliceGrid,
                       final @org.jetbrains.annotations.Nullable it.unimi.dsi.fastutil.longs.LongOpenHashSet sliceChunks) {
            this.level = level;
            this.sliceGrid = sliceGrid;
            this.sliceChunks = sliceChunks;
        }

        @Override
        public boolean isLoaded(final int chunkX, final int chunkZ) {
            if (this.sliceGrid != null) {
                if (this.sliceGrid.contains(chunkX, chunkZ)) {
                    return true;
                }
            } else if (this.sliceChunks != null) {
                // ChunkPos pack layout (inverse of ChunkPos.getX/getZ(long)):
                final long key = (chunkX & 0xffffffffL) | ((chunkZ & 0xffffffffL) << 32);
                if (this.sliceChunks.contains(key)) {
                    return true;
                }
            }
            // ChunkPos pack layout (inverse of ChunkPos.getX/getZ(long)):
            final long key = (chunkX & 0xffffffffL) | ((chunkZ & 0xffffffffL) << 32);
            it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap memo = this.presence;
            if (memo == null) {
                memo = new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
                this.presence = memo;
            } else if (memo.containsKey(key)) {
                return memo.get(key);
            }
            final boolean loaded =
                    this.level.getChunkSource().getChunk(chunkX, chunkZ, false) != null;
            memo.put(key, loaded);
            return loaded;
        }
    }

    private void logOwnershipSkipThrottled(@NotNull final RegionTickContext context,
                                           final int chunkX,
                                           final int chunkZ) {
        final long now = System.nanoTime();
        final long last = lastOwnershipSkipLogNs.get();
        if (now - last < OWNERSHIP_SKIP_LOG_INTERVAL_NS
                || !lastOwnershipSkipLogNs.compareAndSet(last, now)) {
            return;
        }
        LOGGER.warn("[LMiliTickExecutor] Skipping non-owned chunk [{}, {}] in region #{} "
                        + "(skipped so far: {})",
                chunkX, chunkZ, context.regionId, totalOwnershipSkips.get());
    }

    private void logFrontierSkipThrottled(@NotNull final RegionTickContext context,
                                          final int chunkX,
                                          final int chunkZ) {
        final long now = System.nanoTime();
        final long last = lastFrontierInfoNs.get();
        if (now - last < FRONTIER_INFO_INTERVAL_NS
                || !lastFrontierInfoNs.compareAndSet(last, now)) {
            return;
        }
        LOGGER.info("[LMiliTickExecutor] frontier guard: skipping random ticks at [{}, {}] in region #{} "
                        + "(neighbor chunks not loaded; skipped so far: {})",
                chunkX, chunkZ, context.regionId, totalFrontierSkips.get());
    }
    // Mili end

    /**
     * 执行单个 chunk tick。
     *
     * <p>使用 LMili 的同步任务执行器确保安全和性能。
     */
    private void tickChunk(@NotNull RegionTickWorker worker,
                           @NotNull LevelChunk chunk,
                           @NotNull ServerLevel level,
                           @NotNull RegionTickContext context,
                           int randomTickSpeed, boolean ownershipVerified,
                           fun.bm.mili.lmili.thread.regiontick.RandomTickIndexSource.State randomCursor) {
        // Mili start - perf: SyncTaskExecutor 包装已上移至 per-slice（executeSlice），
        // 这里直接执行；慢 chunk 由 executeSliceInner 内计时检测。
        // perf round3: caller already resolved the FULL chunk and
        // verified section ownership this slice; the extra isLoaded
        // lookup per chunk was pure overhead.
        level.tickChunk(chunk, randomTickSpeed, ownershipVerified, randomCursor);
        // Mili end
    }

    /**
     * 从 context 获取 ServerLevel。
     */
    private ServerLevel getServerLevel(@NotNull RegionTickContext context) {
        if (context.region != null && context.region.getData() != null) {
            return context.region.getData().world;
        }
        return null;
    }

    // ---- 配置方法 ----

    public void setTickSpeed(final int speed) { this.tickSpeed = Math.max(0, speed); }

    public int getTickSpeed() { return tickSpeed; }

    public void setSlowChunkTickMs(long ms) { this.slowChunkTickMs = Math.max(1, ms); }

    public void setSliceTimeBudgetMs(long ms) { this.sliceTimeBudgetMs = Math.max(10, ms); }

    // ---- 统计方法 ----

    public long getTotalSlicesExecuted() { return totalSlicesExecuted.get(); }

    public long getTotalChunksExecuted() { return totalChunksExecuted.get(); }

    public long getTotalSlowChunks() { return totalSlowChunks.get(); }

    public long getTotalSliceTimeouts() { return totalSliceTimeouts.get(); }

    /** frontier 守卫累计跳过的 chunk 数（邻居未加载）。 */
    public long getTotalFrontierSkips() { return totalFrontierSkips.get(); }

    /** slice 预算中断累计延后的 chunk 数。 */
    public long getTotalBudgetStops() { return totalBudgetStops.get(); }

    /** 非 owner 跳过累计 chunk 数（review-7）。 */
    public long getTotalOwnershipSkips() { return totalOwnershipSkips.get(); }

    /** SyncTask 准入失败降级直调累计次数（review2-12）。 */
    public long getTotalSyncTaskFallbacks() { return totalSyncTaskFallbacks.get(); }

    /**
     * 获取统计信息。
     *
     * @return 统计信息映射
     */
    public java.util.Map<String, Object> getStats() {
        java.util.Map<String, Object> stats = new java.util.LinkedHashMap<>();
        stats.put("totalSlicesExecuted", totalSlicesExecuted.get());
        stats.put("totalChunksExecuted", totalChunksExecuted.get());
        stats.put("totalSlowChunks", totalSlowChunks.get());
        stats.put("totalSliceTimeouts", totalSliceTimeouts.get());
        stats.put("totalFrontierSkips", totalFrontierSkips.get());
        stats.put("totalBudgetStops", totalBudgetStops.get());
        stats.put("totalOwnershipSkips", totalOwnershipSkips.get());
        stats.put("totalSyncTaskFallbacks", totalSyncTaskFallbacks.get());
        stats.put("tickSpeed", tickSpeed);
        stats.put("slowChunkTickMs", slowChunkTickMs);
        stats.put("sliceTimeBudgetMs", sliceTimeBudgetMs);
        return stats;
    }
}
