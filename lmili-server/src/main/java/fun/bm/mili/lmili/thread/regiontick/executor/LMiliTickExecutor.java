package fun.bm.mili.lmili.thread.regiontick.executor;

import com.mojang.logging.LogUtils;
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
    // Mili end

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
    private static final long OWNERSHIP_SKIP_LOG_INTERVAL_NS = 30_000_000_000L;
    /** SyncTask 准入失败降级直调累计次数。 */
    private final java.util.concurrent.atomic.AtomicLong totalSyncTaskFallbacks =
            new java.util.concurrent.atomic.AtomicLong();
    // Mili end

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
                LOGGER.warn("[LMiliTickExecutor] Slice tick {} in region #{}: {}",
                        result.isTimeout() ? "timed out" : "failed",
                        context.regionId, result.failureReason());
                fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                        .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                                result.isTimeout() ? "sync-task timeout" : "sync-task failure",
                                slice.size());
            }
        }
    }

    private void executeSliceInner(@NotNull RegionTickWorker worker,
                                   @NotNull RegionTickSlice slice,
                                   @NotNull RegionTickContext context) {
        int sliceSize = slice.size();
        if (sliceSize == 0) return;

        ServerLevel level = getServerLevel(context);
        if (level == null) {
            LOGGER.warn("[LMiliTickExecutor] Region #{} has no ServerLevel", context.regionId);
            // not-run 不结清 claim，下一 tick 原版遍补跑。
            fun.bm.mili.lmili.thread.regiontick.ChunkTickDispatcher
                    .markRandomTickPartial(context.regionId, slice.getGenerationId(),
                            "no ServerLevel", sliceSize);
            return;
        }

        long sliceStart = System.nanoTime();
        int chunksExecuted = 0;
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
        stats.put("totalOwnershipSkips", totalOwnershipSkips.get());
        stats.put("totalSyncTaskFallbacks", totalSyncTaskFallbacks.get());
        stats.put("tickSpeed", tickSpeed);
        stats.put("slowChunkTickMs", slowChunkTickMs);
        stats.put("sliceTimeBudgetMs", sliceTimeBudgetMs);
        return stats;
    }
}
