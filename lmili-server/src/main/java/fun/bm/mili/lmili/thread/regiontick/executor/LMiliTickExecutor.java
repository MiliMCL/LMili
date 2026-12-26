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

    /**
     * Mili start - fix: chunk tick 专用同步约束 —— <b>不允许</b> 启用中断敏感 watchdog。
     *
     * <p>watchdog 的中断目标是执行任务的线程本身，而 chunk tick 跑在 region tick worker
     * 上：一个偏慢的 chunk 会直接把 worker 线程 interrupt，导致该 chunk 剩余 tick 逻辑
     * 半途中止（下次 tick 继续），并把中断标志留在共享 worker 上污染后续任务。此外每次
     * 调用都会新建一条平台线程并做一次全 JVM {@code Thread.getAllStackTraces()} 快照，
     * 在低配机器上数量级极大（chunk tick ≈ region × chunk × 20 TPS）。
     *
     * <p>因此这里仅保留“测量 + 报告”，chunk 级异常仍由 {@code SyncTaskExecutor} 的任务体
     * 捕获，整 tick 的卡死则由 ChunkTickDispatcher 的 4s tick 超时兼底。
     */
    private static final fun.bm.mili.api.SyncTaskConstraints CHUNK_TICK_CONSTRAINTS =
            fun.bm.mili.api.SyncTaskConstraints.builder()
                    .timeout(5, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .allowNestedSync(false)
                    .allowBukkitApi(true)
                    .allowNmsAccess(false)
                    .interruptSensitive(false)
                .description("chunk-tick")
                .build();
    // SyncTask 包装 per-slice（同 26.3）：per-chunk 包装每 chunk 一层
    // lambda + ActiveSyncTask + 全局 CHM put/remove，纯记账开销；且准入
    // 失败时旧实现只打 debug，整 chunk 随机刻静默丢失。per-slice 包装
    // 统一调度准入/审计语义不变，准入失败且任务体未运行时降级直调。
    private static final fun.bm.mili.api.SyncTaskConstraints SLICE_TICK_CONSTRAINTS =
            fun.bm.mili.api.SyncTaskConstraints.builder()
                    .timeout(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                    .allowNestedSync(false)
                    .allowBukkitApi(true)
                    .allowNmsAccess(false)
                    .interruptSensitive(false)
                    .description("chunk-tick-slice")
                    .build();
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
    /** 历史字段：随机刻速度已改取 gamerule randomTickSpeed，仅保留 API 兼容。 */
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

    // Mili start - fix: ownership skip / SyncTask fallback 计数
    /** 非 owner 跳过的 chunk 累计数。 */
    private final java.util.concurrent.atomic.AtomicLong totalOwnershipSkips =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastOwnershipSkipLogNs =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final long SLOW_CHUNK_WARN_INTERVAL_NS = 5_000_000_000L;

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
    private static final long OWNERSHIP_SKIP_LOG_INTERVAL_NS = 30_000_000_000L;
    /** SyncTask 准入失败降级直调累计次数。 */
    private final java.util.concurrent.atomic.AtomicLong totalSyncTaskFallbacks =
            new java.util.concurrent.atomic.AtomicLong();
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
        // per-slice SyncTask 包装（见 SLICE_TICK_CONSTRAINTS 注释）。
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
                // 准入失败（嵌套/过载拒绝，任务体根本没跑）降级直调：
                // 旧 per-chunk 实现只打 debug，随机刻静默丢失且 claim
                // 已结清。直调仍在 tick 线程/已安装上下文的 worker 上，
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
            // not-run 不结清 claim，下一 tick 原版遍补跑。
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

        // Mili fix(review-7): 逐 chunk 验证 tick 线程所有权。旧实现只验
        // slice 首 chunk 就把 ownershipVerified=true 传给整 slice：slice
        // 是 entityTickingChunks 列表的连续段而非空间连续段，无法证明
        // 其余 chunk 同属本 region，region 边界迁移/列表陈旧时会对非
        // owner chunk 整段放行 tick。非 owner chunk 跳过本轮（不整段
        // 放行、也不整段放弃），其随机刻由真正 owner 的 region 执行。
        // Mili fix(review2-11): 起始偏移轮转。预算截断点记录为下次
        // 起点并环形推进，尾部 chunk 不再每 tick 被截断饿死。
        final java.util.concurrent.atomic.AtomicInteger offsetRef = sliceStartOffsets
                .computeIfAbsent(context.regionId,
                        k -> new java.util.concurrent.atomic.AtomicInteger());
        final int startOffset = Math.floorMod(offsetRef.get(), sliceSize);
        // perf round3: per-slice memos. Ownership is a property of the
        // 32x32-chunk section for the duration of one tick (region
        // merge/split happens between ticks), so verifying each section
        // once per slice keeps review-7's full verification while
        // removing a getCurrentRegion() call per chunk (44s/5min in
        // spark). Frontier neighbour presence is likewise memoised
        // per slice: 8 getChunk lookups per chunk -> map hits.
        final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap neighbourPresence =
                new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        // perf round5: slice chunk set for the frontier guard. A
        // neighbour that is itself in this slice is loaded by
        // construction, so interior chunks (the overwhelming majority)
        // skip the getChunk lookup chain entirely; only frontier
        // neighbours outside the slice hit the memoised lookup.
        final it.unimi.dsi.fastutil.longs.LongOpenHashSet sliceChunks =
                new it.unimi.dsi.fastutil.longs.LongOpenHashSet(sliceSize);
        for (int j = 0; j < sliceSize; j++) {
            sliceChunks.add(slice.getChunkPos(j));
        }
        int visited = 0;
        int chunkFailures = 0;
        boolean interruptedSlice = false;
        for (int step = 0; step < sliceSize; step++) {
            final int i = (startOffset + step) % sliceSize;
            // Mili start - fix(perf): slice 预算真的「中断」而不只是告警。
            // 原来超预算只打日志，慢 slice（常见于卡在区块加载）会把整个 region tick 拖长；
            // 现在超出即跳出，剩余 chunk 留到下一 tick（随机刻延迟 ≤1 tick）。
            // 至少执行 1 个 chunk，避免低预算配置下完全饿死。
            if (step > 0 && (step & 63) == 0 && ChunkTickFrontierGuardConfig.sliceBudgetStopEnabled) {
                long elapsedMs = (System.nanoTime() - sliceStart) / 1_000_000;
                if (elapsedMs >= sliceTimeBudgetMs) {
                    totalBudgetStops.addAndGet(sliceSize - step);
                    // review2-11: 下次从截断点继续（环形），尾部不饿死。
                    offsetRef.set(i);
                    // review2-2: 预算截断是 partial，claim 不结清。
                    fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                            .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                    "slice budget stop", sliceSize - step);
                    if (LOGGER.isDebugEnabled()) {
                        LOGGER.debug("[LMiliTickExecutor] Region #{} slice budget {}ms reached after {}ms, deferring {}/{} chunks",
                                context.regionId, sliceTimeBudgetMs, elapsedMs, sliceSize - step, sliceSize);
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
            long chunkStart = (step & 63) == 0 ? System.nanoTime() : 0L;
            int chunkX = 0;
            int chunkZ = 0;
            try {
                // Mili fix(review2-12): per-chunk 守卫（所有权/frontier/
                // 取 chunk）移入 try —— 旧实现守卫异常穿透整 slice，
                // 后续 chunk 全部丢失且无 partial 记录。
                long chunkPosLong = slice.getChunkPos(i);
                chunkX = net.minecraft.world.level.ChunkPos.getX(chunkPosLong);
                chunkZ = net.minecraft.world.level.ChunkPos.getZ(chunkPosLong);
                // Mili start - fix(review): 复用统一属主判定（内含 region id + world
                // identity + region tick 世代戳），不再使用本地 sectionKey 记忆。
                // 旧实现的键是 chunkX>>5/chunkZ>>5（隐含 32x32 chunk 分区），
                // 而 Folia 默认 gridExponent=4（16 chunk）：同 slice 内跨区 chunk
                // 会共享 verdict，非属主线程可能被放行（或漏 tick）。
                final boolean ownershipVerified =
                        fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                                .ownsChunkMemoised(level, chunkX, chunkZ);
                // Mili end
                if (!ownershipVerified) {
                    totalOwnershipSkips.incrementAndGet();
                    logOwnershipSkipThrottled(context, chunkX, chunkZ);
                    continue;
                }
                LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, false);
                if (chunk == null) continue;

                // Mili start - fix(perf): frontier 守卫 —— 邻居未 FULL 加载时跳过该 chunk 的随机刻，
                // 避免 SpreadingSnowyBlock 等方块行为经 getBlockState→syncLoad 在区域线程上同步加载区块。
                if (ChunkTickFrontierGuardConfig.frontierGuardEnabled
                        && !neighborsLoaded(level, chunkX, chunkZ, neighbourPresence, sliceChunks)) {
                    totalFrontierSkips.incrementAndGet();
                    logFrontierSkipThrottled(context, chunkX, chunkZ);
                    continue;
                }
                // Mili end

                // 执行 chunk tick
                tickChunk(worker, chunk, level, context, randomTickSpeed, ownershipVerified);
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
                offsetRef.set((i + 1) % sliceSize);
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
        int chunkFailures = 0;
        boolean interruptedSlice = false;
        // 随机刻速度取 gamerule RANDOM_TICK_SPEED（默认 3），与原版
        // iterateTickingChunksFaster 一致。旧实现误传
        // tickRateManager.tickrate()（默认 20），随机刻量约为原版
        // 6.7 倍；且原版遍未门控时与 LMili 遍双跑。现原版遍由
        // ChunkTickDispatcher claim 账本门控，本遍为唯一执行者。
        final int randomTickSpeed = Math.max(0,
                level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED));
        // 逐 chunk 验证所有权（32x32 section 内 memo 一次）：slice 是
        // entityTickingChunks 的连续段而非空间连续段，region 边界
        // 迁移/列表陈旧时非 owner chunk 必须跳过（其随机刻由真正
        // owner 执行），不得整段放行。worker 已安装 region 上下文，
        // isTickThreadFor 对本 region chunk 返回 true。
        final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap sectionOwnership =
                new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        // 标记 slice 执行线程：optimiseRandomTick 门控据此区分 LMili
        // 遍与原版遍（见 ChunkTickDispatcher.shouldSkipVanillaRandomTick）。
        final boolean prevInSlice = fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                .enterSliceExecution();
        try {
            for (int i = 0; i < sliceSize; i++) {
                int chunkX = 0;
                int chunkZ = 0;
                long chunkStart = (i & 63) == 0 ? System.nanoTime() : 0L;
                try {
                    long chunkPosLong = slice.getChunkPos(i);
                    chunkX = net.minecraft.world.level.ChunkPos.getX(chunkPosLong);
                    chunkZ = net.minecraft.world.level.ChunkPos.getZ(chunkPosLong);
                    final long sectionKey = ((long) (chunkX >> 5) << 32)
                            | ((chunkZ >> 5) & 0xffffffffL);
                    final boolean owned;
                    if (sectionOwnership.containsKey(sectionKey)) {
                        owned = sectionOwnership.get(sectionKey);
                    } else {
                        owned = ca.spottedleaf.moonrise.common.util.TickThread
                                .isTickThreadFor(level, chunkX, chunkZ);
                        sectionOwnership.put(sectionKey, owned);
                    }
                    if (!owned) {
                        totalOwnershipSkips.incrementAndGet();
                        logOwnershipSkipThrottled(context, chunkX, chunkZ);
                        continue;
                    }
                    LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, false);
                    if (chunk == null) continue;
                    level.tickChunk(chunk, randomTickSpeed);
                    chunksExecuted++;
                } catch (OutOfMemoryError oom) {
                    // OOM 中断整 slice，不再逐 chunk 继续分配放大压力；
                    // 剩余 chunk 记 partial 下 tick 补跑。
                    LOGGER.error("[LMiliTickExecutor] OOM ticking chunk [{}, {}] in region #{}; "
                                    + "interrupting slice ({}/{} visited)",
                            chunkX, chunkZ, context.regionId, i + 1, sliceSize, oom);
                    chunkFailures++;
                    fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                            .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                    "OOM", sliceSize - i);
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
            }
        } finally {
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .exitSliceExecution(prevInSlice);
        }
        if (chunkFailures > 0 && !interruptedSlice) {
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                            "chunk errors", chunkFailures);
        }
        if (!interruptedSlice) {
            // 完整走完一圈：偏移归零，下一 tick 回到自然顺序。
            offsetRef.set(0);
        }
        if (chunkFailures > 0 && !interruptedSlice) {
            // review2-2: 单 chunk 异常是 partial，claim 不结清。
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                            "chunk errors", chunkFailures);
        }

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

    /** 实际调用：用「不创建/不加载」的查询探测邻居（{@code getChunk(x,z,false)}，
     * perf round4: status 变体每邻居多一层 holder 状态解析，slice 侧约 7.7ms/tick）。 */
    private static boolean neighborsLoaded(final ServerLevel level, final int chunkX, final int chunkZ) {
        final boolean checkDiagonal = ChunkTickFrontierGuardConfig.frontierGuardCheckDiagonal;
        return neighborsLoaded((x, z) -> level.getChunkSource().getChunk(x, z, false) != null,
                chunkX, chunkZ, checkDiagonal);
    }

    // perf round3: slice-local memoised variant (see executeSliceInner).
    private static boolean neighborsLoaded(final ServerLevel level, final int chunkX, final int chunkZ,
                                           final it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap presence,
                                           final it.unimi.dsi.fastutil.longs.LongOpenHashSet sliceChunks) {
        final boolean checkDiagonal = ChunkTickFrontierGuardConfig.frontierGuardCheckDiagonal;
        return neighborsLoaded((x, z) -> {
            // ChunkPos pack layout (inverse of ChunkPos.getX/getZ(long)):
            final long key = (x & 0xffffffffL) | ((z & 0xffffffffL) << 32);
            if (sliceChunks.contains(key)) {
                return true;
            }
            if (presence.containsKey(key)) {
                return presence.get(key);
            }
            final boolean loaded = level.getChunkSource().getChunk(x, z, false) != null;
            presence.put(key, loaded);
            return loaded;
        }, chunkX, chunkZ, checkDiagonal);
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
                           int randomTickSpeed, boolean ownershipVerified) {
        // Mili start - perf: SyncTaskExecutor 包装已上移至 per-slice（executeSlice），
        // 这里直接执行；慢 chunk 由 executeSliceInner 内计时检测。
        // perf round3: caller already resolved the FULL chunk and
        // verified section ownership this slice; the extra isLoaded
        // lookup per chunk was pure overhead.
        level.tickChunk(chunk, randomTickSpeed, ownershipVerified);
        // Mili end
    }

    // Mili start - fix: 慢 chunk 节流告警（首次立即输出，之后每 5s 至多一次）
    private void logSlowChunkThrottled(@NotNull final LevelChunk chunk,
                                       @NotNull final RegionTickContext context) {
        final long now = System.nanoTime();
        final long last = lastSlowChunkWarnNs.get();
        if (now - last < SLOW_CHUNK_WARN_INTERVAL_NS
                || !lastSlowChunkWarnNs.compareAndSet(last, now)) {
            return;
        }
        LOGGER.warn("[LMiliTickExecutor] slow chunk tick [{}, {}] in region #{} "
                        + "(slow chunks so far: {}, threshold {}ms)",
                chunk.getPos().x(), chunk.getPos().z(), context.regionId,
                totalSlowChunks.get(), CHUNK_TICK_CONSTRAINTS.timeoutMs());
    }
    // Mili end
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
    public long getTotalOwnershipSkips() { return totalOwnershipSkips.get(); }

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
        stats.put("totalOwnershipSkips", totalOwnershipSkips.get());
        stats.put("totalSyncTaskFallbacks", totalSyncTaskFallbacks.get());
        stats.put("tickSpeed", tickSpeed);
        stats.put("slowChunkTickMs", slowChunkTickMs);
        stats.put("sliceTimeBudgetMs", sliceTimeBudgetMs);
        return stats;
    }
}
