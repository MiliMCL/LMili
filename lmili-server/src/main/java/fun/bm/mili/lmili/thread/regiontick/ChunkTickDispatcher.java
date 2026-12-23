package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.lmili.enums.EnumChunkParallelMode;
import fun.bm.mili.lmili.thread.runtime.AdaptiveSlicer;
import fun.bm.mili.lmili.thread.runtime.RegionSliceTask;
import fun.bm.mili.lmili.thread.runtime.RuntimeTask;
import fun.bm.mili.lmili.thread.runtime.SliceCostCalculator;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntime;
import fun.bm.mili.lmili.thread.runtime.UnifiedRuntimeHolder;
import fun.bm.mili.lmili.thread.runtime.generation.TickGeneration;
import fun.bm.mili.lmili.thread.runtime.metrics.RuntimeMetrics;
import fun.bm.mili.lmili.thread.scheduler.isolation.TaskIsolationManager;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import io.papermc.paper.threadedregions.TickRegions;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Chunk Tick 分派器 —— 管理 region 内部的并行 chunk tick。
 *
 * <p>根据配置与区域 chunk 数量决定执行策略：
 * <ul>
 *   <li>chunk-parallel-mode = serial：无论 chunk 数多少，region 内全部 chunk 严格串行
 *       （与 Folia 原版 tick 语义一致 —— 红石/时序敏感服使用）</li>
 *   <li>chunk-parallel-mode = parallel（默认）且 chunk 数低于 parallelismThreshold：
 *       单线程同步执行（无调度开销）</li>
 *   <li>parallel 且 virtual 模式：多 virtual thread 并行执行 slices</li>
 *   <li>parallel 且 platform 模式：分发给 worker 队列执行</li>
 * </ul>
 *
 * <h3>Generation 保证</h3>
 * <ul>
 *   <li>每个 slice 创建时绑定 generationId</li>
 *   <li>完成时使用 generationId 验证</li>
 *   <li>超时/cancel 不会影响新 Generation</li>
 * </ul>
 *
 * <h3>稳定性保证</h3>
 * <ul>
 *   <li>所有路径都有 try-finally 保护，确保 tick 状态始终恢复</li>
 *   <li>超时后进入 DRAINING → CANCELLED 状态机</li>
 *   <li>单个 slice 失败不影响其他 slice 执行</li>
 *   <li>资源泄漏防护：asyncCatcher 引用计数始终正确释放</li>
 * </ul>
 */
public final class ChunkTickDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();
    // Mili start - perf: true parallel slice execution. Dedicated platform-thread
    // pool of MiliTickThread workers (not virtual: no carrier self-lock with the
    // waiting tick thread; MiliTickThread carries moonrise region context fields
    // so TickThread ownership checks pass on workers). Workers are part of LMili's
    // unified scheduling: slices are DAG chunk_tick nodes admitted by
    // RegionTickDispatcher, executed here, joined before the tick proceeds.
    public static final int SLICE_WORKERS =
            Math.max(2, Runtime.getRuntime().availableProcessors() - 1);
    public static final java.util.concurrent.ExecutorService SLICE_POOL =
            new FairSliceExecutor(
                    java.util.concurrent.Executors.newFixedThreadPool(SLICE_WORKERS, new java.util.concurrent.ThreadFactory() {
                        private final java.util.concurrent.atomic.AtomicInteger seq =
                                new java.util.concurrent.atomic.AtomicInteger();
                        @Override
                        public Thread newThread(@NotNull final Runnable r) {
                            return new fun.bm.mili.lmili.thread.scheduler.MiliTickThread(
                                    r, "MiliSliceWorker-" + seq.getAndIncrement());
                        }
                    }),
                    SLICE_WORKERS);

    /**
     * Mili start - fix(review-6): SLICE_POOL 多 region 公平性。
     *
     * <p>旧实现是单个 FIFO 队列：一个大 region 一次提交 2×workers 个 slice 后，
     * 后到 region 的 slice 只能排在整批之后，多 region 并发时小 region 被饿死到
     * 大 region 整批跑完（且每 tick 重演）。本执行器按 region 分队列 + 轮转派发：
     * 每派发一个 slice，该 region 就排到轮转队尾；新 region 至多等
     * 「当前排队 region 数」次派发就能拿到 worker，不会被单个 region 的整批
     * slice 饿死。单 region 时行为与旧 FIFO 一致（不限制在飞数，不牺牲单
     * region 并行度）。底层仍是同一批 MiliTickThread worker（统一调度内，
     * 不新起线程）；在飞数上限 = SLICE_WORKERS，超出部分留在本执行器队列。</p>
     *
     * <p>未显式标注 region 的 {@link #execute(Runnable)}（如 NaturalSpawner）
     * 按提交线程当前 region 归桶，无 region 上下文时归入全局桶 -1，同样参与
     * 轮转，不会绕过公平性。</p>
     */
    static final class FairSliceExecutor extends java.util.concurrent.AbstractExecutorService {
        private final java.util.concurrent.ExecutorService pool;
        private final int maxRunning;
        private final Object lock = new Object();
        private final java.util.Map<Long, java.util.ArrayDeque<Runnable>> queues =
                new java.util.HashMap<>();
        private final java.util.ArrayDeque<Long> rotation = new java.util.ArrayDeque<>();
        private int running;
        private boolean shutdown;

        FairSliceExecutor(final java.util.concurrent.ExecutorService pool, final int maxRunning) {
            this.pool = pool;
            this.maxRunning = Math.max(1, maxRunning);
        }

        @Override
        public void execute(@NotNull final Runnable task) {
            long regionId = -1L;
            try {
                final var region = io.papermc.paper.threadedregions.TickRegionScheduler
                        .getCurrentRegion();
                if (region != null) {
                    regionId = region.id;
                }
            } catch (Throwable ignored) {
                // 无 region 上下文（启动/全局线程）：归全局桶
            }
            executeForRegion(regionId, task);
        }

        void executeForRegion(final long regionId, @NotNull final Runnable task) {
            synchronized (lock) {
                if (shutdown) {
                    throw new java.util.concurrent.RejectedExecutionException(
                            "SLICE_POOL is shut down");
                }
                java.util.ArrayDeque<Runnable> queue = queues.get(regionId);
                if (queue == null) {
                    queue = new java.util.ArrayDeque<>();
                    queues.put(regionId, queue);
                    rotation.addLast(regionId);
                }
                queue.addLast(task);
                pumpLocked();
            }
        }

        /** 调用方须持有 lock。轮转派发：每派一个 slice，该 region 排到队尾。 */
        private void pumpLocked() {
            while (running < maxRunning && !rotation.isEmpty()) {
                final long regionId = rotation.pollFirst();
                final java.util.ArrayDeque<Runnable> queue = queues.get(regionId);
                if (queue == null || queue.isEmpty()) {
                    queues.remove(regionId);
                    continue;
                }
                final Runnable task = queue.pollFirst();
                if (!queue.isEmpty()) {
                    rotation.addLast(regionId);
                } else {
                    queues.remove(regionId);
                }
                running++;
                try {
                    pool.execute(() -> {
                        try {
                            task.run();
                        } catch (Throwable t) {
                            // Mili fix(review-5): worker 异常不得静默吞掉。
                            // FutureTask 自行捕获异常，这里只兜裸 Runnable。
                            LOGGER.error("[RegionTickPool] Slice worker task failed", t);
                        } finally {
                            synchronized (lock) {
                                running--;
                                pumpLocked();
                            }
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    running--;
                    LOGGER.error("[RegionTickPool] Slice pool rejected task for region #{}; "
                            + "running inline on submitting thread", regionId, rejected);
                    // 拒绝时内联执行，避免调用方 latch 永久等待（review-5）。
                    // 仍在 lock 内：任务本身不再向本执行器提交并等待时无死锁风险；
                    // 若任务反过来 executeForRegion，synchronized 可重入。
                    task.run();
                }
            }
        }

        int pendingCount() {
            synchronized (lock) {
                int pending = running;
                for (final java.util.ArrayDeque<Runnable> queue : queues.values()) {
                    pending += queue.size();
                }
                return pending;
            }
        }

        @Override
        public void shutdown() {
            synchronized (lock) {
                shutdown = true;
            }
            pool.shutdown();
        }

        @Override
        public java.util.List<Runnable> shutdownNow() {
            final java.util.List<Runnable> drained = new java.util.ArrayList<>();
            synchronized (lock) {
                shutdown = true;
                for (final java.util.ArrayDeque<Runnable> queue : queues.values()) {
                    drained.addAll(queue);
                }
                queues.clear();
                rotation.clear();
            }
            drained.addAll(pool.shutdownNow());
            return drained;
        }

        @Override
        public boolean isShutdown() {
            synchronized (lock) {
                return shutdown;
            }
        }

        @Override
        public boolean isTerminated() {
            return pool.isTerminated();
        }

        @Override
        public boolean awaitTermination(final long timeout,
                                        @NotNull final java.util.concurrent.TimeUnit unit)
                throws InterruptedException {
            return pool.awaitTermination(timeout, unit);
        }
    }

    /** 显式标注 region 的 slice 提交（公平轮转按 region 分桶）。 */
    public static void executeSlice(final long regionId, @NotNull final Runnable task) {
        ((FairSliceExecutor) SLICE_POOL).executeForRegion(regionId, task);
    }

    /**
     * Mili fix(review-5): 等待 worker 全部结束，<b>绝不提前放行</b>。
     *
     * <p>旧写法 {@code try { latch.await(); } catch (InterruptedException e)
     * { interrupt(); }} 在 tick 线程被中断时会直接穿过等待，调用方随即 drain
     * deferred ops / 进入下一 tick，与仍在运行的 worker 并发写同一批
     * chunk/实体。这里超时只打日志继续等，中断只记标志继续等，全部 worker
     * 结束后才恢复中断标志。worker 真正卡死时本 tick 会一直等下去 —— 那是
     * watchdog/重启的领域；提前放行换来的并发写损坏更糟。</p>
     */
    public static void awaitWorkers(@NotNull final java.util.concurrent.CountDownLatch latch,
                                    @NotNull final String label,
                                    final long regionId) {
        boolean interrupted = false;
        final long startNanos = System.nanoTime();
        long lastLogNanos = startNanos;
        while (true) {
            try {
                if (latch.await(1L, TimeUnit.SECONDS)) {
                    break;
                }
                final long now = System.nanoTime();
                if (now - lastLogNanos >= TimeUnit.SECONDS.toNanos(5L)) {
                    lastLogNanos = now;
                    LOGGER.warn("[RegionTickPool] Still waiting for {} workers in region #{} "
                                    + "({} remaining, {}ms elapsed); not proceeding",
                            label, regionId, latch.getCount(),
                            TimeUnit.NANOSECONDS.toMillis(now - startNanos));
                }
            } catch (InterruptedException e) {
                interrupted = true;
                LOGGER.warn("[RegionTickPool] Interrupted while waiting for {} workers in "
                        + "region #{}; continuing to wait", label, regionId);
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Mili start - fix(review-4): straggler 代际/所有权栅栏。
     *
     * <p>slice 超时后旧实现只在 fence 窗口内有界等待，窗口过后就 endTick，
     * 下一 tick 重新 dispatch 同一批 chunk，与未结束的 straggler 并发写。
     * 现在超时未结束的 generation 登记栅栏：栅栏未清（remaining&gt;0）期间，
     * 该 region 的 chunk dispatch 与原版随机刻兜底都跳过，不重入同一批
     * chunk；最后一个 straggler 结束时由其回调自动摘除栅栏，下一 tick
     * 恢复。代价是该 region 在 straggler 结束前少 tick 若干轮 —— 安全优先，
     * 且有节流日志可观测。region 注销时栅栏一并清理（见 unregister）。</p>
     */
    private static final ConcurrentHashMap<Long, StragglerFence> STRAGGLER_FENCES =
            new ConcurrentHashMap<>();

    static final class StragglerFence {
        final long regionId;
        final long generationId;
        final AtomicInteger remaining;
        private final java.util.concurrent.atomic.AtomicIntegerArray doneFlags;
        final long createdNanos = System.nanoTime();
        volatile long lastLogNanos;

        StragglerFence(final long regionId, final long generationId, final int sliceCount) {
            this.regionId = regionId;
            this.generationId = generationId;
            this.remaining = new AtomicInteger(Math.max(0, sliceCount));
            this.doneFlags = new java.util.concurrent.atomic.AtomicIntegerArray(
                    Math.max(0, sliceCount));
        }

        /**
         * slice 真正结束时调用（worker finally / DAG 完成回调 / 失败路径）。
         * 按 sliceIndex 恰好结算一次，重复调用无副作用 —— worker 返回与
         * DAG stage 完成是两个不同时刻，任一先到都不应重复扣减。
         */
        void sliceDone(final int sliceIndex) {
            if (sliceIndex < 0 || sliceIndex >= doneFlags.length()) {
                return;
            }
            if (doneFlags.compareAndSet(sliceIndex, 0, 1)
                    && remaining.decrementAndGet() == 0) {
                STRAGGLER_FENCES.remove(regionId, this);
            }
        }

        boolean active() {
            return remaining.get() > 0;
        }

        boolean isSettled(final int sliceIndex) {
            return sliceIndex < 0 || sliceIndex >= doneFlags.length()
                    || doneFlags.get(sliceIndex) != 0;
        }
    }

    /** 超时后登记栅栏；登记竞态下若 straggler 恰好全部结束，立即摘除。 */
    private static void registerStragglerFence(@NotNull final StragglerFence fence) {
        if (!fence.active()) {
            return;
        }
        STRAGGLER_FENCES.put(fence.regionId, fence);
        if (!fence.active()) {
            STRAGGLER_FENCES.remove(fence.regionId, fence);
            return;
        }
        LOGGER.warn("[RegionTickPool] Region #{} gen={} has {} straggler slice(s) after "
                        + "timeout; chunk tick fenced until they finish",
                fence.regionId, fence.generationId, fence.remaining.get());
    }

    /** 该 region 是否有未结束的 straggler slice（原版随机刻兜底也必须避让）。 */
    public static boolean hasActiveStraggler(final long regionId) {
        final StragglerFence fence = STRAGGLER_FENCES.get(regionId);
        if (fence == null) {
            return false;
        }
        if (!fence.active()) {
            STRAGGLER_FENCES.remove(regionId, fence);
            return false;
        }
        return true;
    }
    // Mili end

    /**
     * Mili start - fix(review-8): 随机刻覆盖账本。
     *
     * <p>ServerChunkCache 在 DAG dispatch 之前运行，旧门控只看
     * RegionTickDispatcher 实例是否存在就整遍跳过原版随机刻：dispatch
     * 未覆盖的那一 tick（regionId=0、executor 未注册、dispatch 抛异常、
     * dispatcher 已 shutdown 等）随机刻直接丢失且无兜底。现在
     * ServerChunkCache 每 tick 先 {@link #claimRandomTickPass} 记一笔
     * claim，DAG dispatch 真正执行后 {@link #markRandomTickCovered}
     * 结清；下一 tick 发现上一笔 claim 未结清且世界有玩家时，原版遍
     * 补跑一遍（与本 tick DAG 叠加恰好补回丢失的一遍）。世界无玩家时
     * 不补跑 —— 空世界剥离/空转跳过是有意行为，不与之对抗。straggler
     * 栅栏期间两条路径都跳过（review-4），claim 直接结清防补跑重入。</p>
     */
    private static final int CLAIM_PENDING = 1;
    private static final int CLAIM_COVERED = 2;
    private static final ConcurrentHashMap<Long, Integer> RANDOM_TICK_CLAIMS =
            new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong LAST_UNCOVERED_LOG_NS =
            new java.util.concurrent.atomic.AtomicLong(0L);

    /**
     * 原版随机刻遍的门控判定（每 region 每 tick 调用一次，DAG dispatch 之前）。
     *
     * @return true 表示 DAG 上一 tick 未覆盖、本 tick 应补跑原版遍
     */
    public static boolean claimRandomTickPass(final long regionId,
                                              final boolean worldHasPlayers) {
        if (hasActiveStraggler(regionId)) {
            RANDOM_TICK_CLAIMS.put(regionId, CLAIM_COVERED);
            return false;
        }
        if (!worldHasPlayers) {
            RANDOM_TICK_CLAIMS.put(regionId, CLAIM_COVERED);
            return false;
        }
        final Integer prev = RANDOM_TICK_CLAIMS.put(regionId, CLAIM_PENDING);
        if (prev != null && prev == CLAIM_PENDING) {
            final long now = System.nanoTime();
            final long last = LAST_UNCOVERED_LOG_NS.get();
            if (now - last >= TimeUnit.SECONDS.toNanos(5L)
                    && LAST_UNCOVERED_LOG_NS.compareAndSet(last, now)) {
                LOGGER.warn("[RegionTickPool] Region #{} random ticks were not covered by "
                        + "DAG chunk_tick last tick; running vanilla pass as fallback",
                        regionId);
            }
            return true;
        }
        return false;
    }

    /** DAG dispatch 真正执行（或栅栏跳过）后结清本 tick 的 claim。 */
    static void markRandomTickCovered(final long regionId) {
        RANDOM_TICK_CLAIMS.put(regionId, CLAIM_COVERED);
    }
    // Mili end
    // Mili end
    private static final long SLOW_TICK_THRESHOLD_MS = 50;
    // Tick 间隔：50ms (20 TPS)
    private static final long TICK_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /**
     * Mili start - fix: 零完成熔断阈值 —— 同一 region 连续多少轮「零完成」后降级为单 slice。
     */
    private static final int ZERO_COMPLETE_DEGRADE_THRESHOLD = 2;

    /**
     * Mili start - fix(P1): 超时后等待 straggler slice 终止的上限（<< 一个 tick 周期）。
     * cancel(true) 只是中断请求；若不等它真正结束就允许下一 generation 开始，
     * 旧 slice 会与新 generation 并发写同一批 chunk（跨代数据竞争）。
     */
    private static final long STRAGGLER_FENCE_NS = TimeUnit.MILLISECONDS.toNanos(150);
    // Mili end

    private final WorkerPoolManager poolManager;
    private final int parallelismThreshold;
    private final int sliceSize;
    private final AsyncCatcherManager asyncCatcherManager;
    private final RegionDiagnostics diagnostics;

    // P1: Adaptive Slicer 用于动态 slice 大小调整
    private final AdaptiveSlicer adaptiveSlicer;
    private final ConcurrentHashMap<Long, AdaptiveSlicer.RegionAdaptiveSlicer> regionSlicers = new ConcurrentHashMap<>();

    // 全局统计
    private final AtomicInteger totalTimeouts = new AtomicInteger(0);
    private final AtomicInteger totalErrors = new AtomicInteger(0);

    /**
     * Mili start - fix: 零完成熔断器 —— 连续多轮「零完成」的 region 降级为单 slice，
     * 避免它继续向全局 carrier 队列倾倒大量并行 slice 而拖垮其它 region。
     */
    private final ConcurrentHashMap<Long, ZeroCompleteTracker> zeroCompleteTrackers
            = new ConcurrentHashMap<>();

    public ChunkTickDispatcher(WorkerPoolManager poolManager,
                                int parallelismThreshold,
                                int sliceSize,
                                AsyncCatcherManager asyncCatcherManager,
                                RegionDiagnostics diagnostics) {
        this.poolManager = poolManager;
        this.parallelismThreshold = parallelismThreshold;
        this.sliceSize = sliceSize;
        this.asyncCatcherManager = asyncCatcherManager;
        this.diagnostics = diagnostics;
        this.adaptiveSlicer = new AdaptiveSlicer();
    }

    /**
     * 分派 region chunk tick 任务 —— 主入口。
     *
     * <p>此方法在 region tick 线程上调用，会阻塞直到所有 chunk tick 完成或超时。</p>
     */
    public void dispatch(@NotNull final RegionTickContext context) {
        if (context.regionId == 0L) return;

        // Mili fix(review-4): straggler 栅栏未清时整轮跳过，不与上一代
        // 未结束的 slice 并发 tick 同一批 chunk。claim 同步结清，防止
        // 原版随机刻补跑重入（review-8）。
        final StragglerFence activeFence = STRAGGLER_FENCES.get(context.regionId);
        if (activeFence != null && activeFence.active()) {
            markRandomTickCovered(context.regionId);
            final long now = System.nanoTime();
            if (now - activeFence.lastLogNanos >= TimeUnit.SECONDS.toNanos(5L)) {
                activeFence.lastLogNanos = now;
                LOGGER.warn("[RegionTickPool] Region #{} chunk tick skipped: {} straggler "
                                + "slice(s) from gen={} still running ({}ms)",
                        context.regionId, activeFence.remaining.get(),
                        activeFence.generationId,
                        TimeUnit.NANOSECONDS.toMillis(now - activeFence.createdNanos));
            }
            return;
        }

        // Mili start - perf(P0-1): 随机刻派发范围收敛到 entityTickingChunks（与原版
        // iterateTickingChunksFaster 同集合），不再对全部 ownedChunks（含 view-distance
        // 边界非 ticking chunk）做第二遍。DAG chunk_tick 成为随机刻唯一执行者，
        // 原版遍由 ServerChunkCache 门控跳过。ownedChunks 仅作所有权/边界判定与回退。
        long[] chunkArray = null;
        final RegionizedWorldData regionData0 = captureRegionData(context);
        if (regionData0 != null) {
            final var ticking = regionData0.getEntityTickingChunks();
            final net.minecraft.world.level.chunk.LevelChunk[] raw = ticking.getRawDataUnchecked();
            final int size = ticking.size();
            chunkArray = new long[size];
            for (int i = 0; i < size; i++) {
                chunkArray[i] = raw[i].getPos().pack();
            }
        }
        if (chunkArray == null) {
            chunkArray = context.getOwnedChunks().toLongArray();
        }
        final long[] dispatchChunks = chunkArray;
        int chunkCount = dispatchChunks.length;
        if (chunkCount == 0) {
            markRandomTickCovered(context.regionId);
            return;
        }
        // Mili end

        long startNanos = System.nanoTime();
        // 修复：region 内并行模式可切换（experiment.region_tick_pool.chunk-parallel-mode）。
        // serial 模式给红石/时序敏感服一个与 Folia 原版语义一致的选项，同时保留
        // 共享 worker 池与虚拟线程的调度收益 —— 这是"两个身份"的支点。
        // 每次 dispatch 都读配置，热重载即时生效。
        final boolean serialMode =
                RegionTickPoolConfig.chunkParallelMode == EnumChunkParallelMode.SERIAL;
        final String modeLabel = serialMode ? "serial"
                : poolManager.isVirtualThreadMode() ? "virtual" : "platform";
        boolean tickTimedOut = false;
        // Mili start - fix: 零完成降级 —— 连续多轮零完成的 region 不再走并行切片，
        // 改为单 slice 串行，立即减少对全局 carrier 队列的压力。
        final boolean degraded = isDegraded(context.regionId);
        try {
            if (serialMode || degraded || chunkCount < parallelismThreshold) {
                if (degraded && !serialMode && chunkCount >= parallelismThreshold) {
                    LOGGER.warn("[RegionTickPool] Region #{} degraded to single-slice "
                                    + "after consecutive zero-completion ticks", context.regionId);
                }
                tickTimedOut = !dispatchSingleSlice(context, dispatchChunks);
            } else if (poolManager.isVirtualThreadMode()) {
                tickTimedOut = !dispatchParallelVirtual(context, dispatchChunks);
            } else {
                tickTimedOut = !dispatchParallelPlatform(context, dispatchChunks);
            }
            // Mili fix(review-8): DAG 已真正执行本轮 chunk_tick，结清 claim。
            // 抛异常时不结清，下一 tick 原版遍补跑。
            markRandomTickCovered(context.regionId);
        } catch (Throwable throwable) {
            diagnostics.recordError();
            totalErrors.incrementAndGet();
            LOGGER.error("[RegionTickPool] dispatchTick failed for region #{}", context.regionId, throwable);
            // 确保 tick 状态恢复
            context.forceReset();
        } finally {
            long elapsed = System.nanoTime() - startNanos;
            diagnostics.recordTick(elapsed);

            // P4 接入：把本次 region tick 喂给 RuntimeMetrics 全指标链
            //（P50/P95/P99、TPS 窗口）。此前 RuntimeMetrics 从未被构造，整条链是断的。
            final RuntimeMetrics runtimeMetrics = UnifiedRuntimeHolder.metrics();
            if (runtimeMetrics != null) {
                runtimeMetrics.recordTick(elapsed, tickTimedOut);
            }

            // 慢 tick 告警
            long elapsedMs = elapsed / 1_000_000;
            if (elapsedMs > SLOW_TICK_THRESHOLD_MS) {
                LOGGER.warn("[RegionTickPool] SLOW tick in region #{}: {}ms (chunks={}, mode={})",
                        context.regionId, elapsedMs, chunkCount, modeLabel);

                // P4 接入：长尾 Tick 结构化事件（§12，soft/hard 预算在装配期设定）。
                // 此前 DiagnosticsHolder 永远为 null，record() 全部静默丢弃。
                fun.bm.mili.lmili.runtime.diagnostics.DiagnosticsHolder.record(
                        diagnostics.getTotalTicksDispatched(), context.regionId,
                        Thread.currentThread(), "chunk-tick:" + modeLabel, elapsed,
                        fun.bm.mili.lmili.thread.runtime.diagnostics.LongTailTickDiagnostics.BlockingReason.UNKNOWN,
                        0L, 0, 0L, 0, false, 0);
            }

            // Mili start - fix: 零完成采样 → 降级熔断 + 任务隔离上报。
            final boolean zeroComplete = context.isLastTickZeroCompletion();
            updateZeroCompleteTracker(context.regionId, zeroComplete);
            final TaskIsolationManager isolator = TaskIsolationManager.current();
            if (isolator != null && context.regionId >= 0L) {
                isolator.onRegionTickSample(context.regionId, elapsed, tickTimedOut, zeroComplete);
            }
            // Mili end

            // 诊断日志（按配置间隔输出，0 为禁用）
            final int statsInterval = fun.bm.mili.config.modules.experiment.RegionTickPoolConfig.statsLogInterval;
            if (statsInterval > 0) {
                long total = diagnostics.getTotalTicksDispatched();
                if (total % statsInterval == 0L) {
                    LOGGER.info("[RegionTickPool] Stats: total_ticks={}, errors={}, timeouts={}, max_tick_ms={}, pending={}",
                            total, diagnostics.getTotalErrors(), totalTimeouts.get(),
                            diagnostics.getMaxTickDurationMs(), getPendingChunkTickCount());
                }
            }
        }
    }

    /**
     * 单 slice 同步 tick —— 小 region 专用。
     *
     * <p>P0-2 重构：移除内部 {@code executeSlice().join()} 的 region tick 线程阻塞。
     * 改为：提交 DAG → 立即返回；调用 {@code awaitTickCompletion()} 在统一的 slice
     * barrier 上等待 DAG 完成回调驱动 {@code arriveSlice}。这正是计划 §2.2 要求的
     * "submit DAG → continue → Completion Barrier" 语义。</p>
     */
    private boolean dispatchSingleSlice(@NotNull final RegionTickContext context, final long[] chunkArray) {
        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(1, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} single-slice tick skipped — already ticking",
                    context.regionId);
            return true;
        }

        long generationId = gen.generationId();
        final StragglerFence fence = new StragglerFence(context.regionId, generationId, 1);
        boolean completed = true;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                // P0-2：非阻塞提交；返回 CompletionStage 表示 DAG 完成（成功/失败/取消）。
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                // 连接完成阶段到 slice barrier —— arriveSlice/failSlice 由 DAG 完成回调驱动，
                // 而不是 region tick 线程同步调用。endTick 由调用方（外层 finally）执行。
                wireSliceCompletion(context, generationId, stage, fence, 0);
            } else {
                // Mili fix(review-8): 没有注册 executor 时旧实现只登记到达、
                // 随机刻整遍丢失。现在在 tick 线程串行兜底执行随机刻。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{}; "
                        + "running serial random-tick fallback", context.regionId);
                serialRandomTickFallback(context, chunkArray);
                context.arriveSlice(generationId);
                fence.sliceDone(0);
            }
            // P0-2：在统一的 slice barrier 上等待 DAG 完成（替代旧的内部 join()）。
            // tick 线程被 CountDownLatch.await 阻塞，但不再因 executor 实现细节而被卡死。
            completed = context.awaitTickCompletion();
            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Single-slice tick timed out for region #{} "
                                + "(completed={}/{})",
                        context.regionId, context.getCompletedSlices(), context.getExpectedSlices());
                context.checkTimeout();
                // Mili fix(review-4): DAG stage 未结束则登记栅栏，下一 tick 不重入。
                registerStragglerFence(fence);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            fence.sliceDone(0);
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * Virtual Thread 并行模式 —— 将 chunks 拆分为多个 slice，
     * 每个 slice 作为一个 virtual thread 并行执行。
     *
     * <p><b>稳定性保证</b>：
     * <ul>
     *   <li>asyncCatcher 引用计数在 finally 中释放</li>
     *   <li>超时后进入 DRAINING 状态</li>
     *   <li>单个 slice 失败不影响其他 slice</li>
     *   <li>旧 Generation 的迟到完成不会影响新 Generation</li>
     * </ul>
     *
     * <h3>P1 Adaptive Slicing</h3>
     * <p>根据 {@link AdaptiveSlicer} 动态计算 slice 大小，
     * 目标约 2-4ms estimated work/slice。
     */
    private boolean dispatchParallelVirtual(@NotNull final RegionTickContext context, final long[] chunkArray) {
        final long regionId = context.regionId;
        int total = chunkArray.length;

        // P1: 使用 Adaptive Slicer 动态计算 slice 大小
        int dynamicSliceSize = calculateDynamicSliceSize(regionId, total);
        // Mili start - perf: parallel slices sized to ~2 per worker (contiguous
        // ranges keep spatial locality; boundary cross-writes are the same class
        // Folia accepts between regions). Serial sizing (16) would drown in
        // submission overhead.
        int actualSliceSize = Math.max(1, Math.min(sliceSize, dynamicSliceSize));
        actualSliceSize = Math.max(actualSliceSize,
                (total + SLICE_WORKERS * 2 - 1) / (SLICE_WORKERS * 2));
        int sliceCount = Math.max(1, (total + actualSliceSize - 1) / actualSliceSize);
        // Mili end

        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(sliceCount, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} virtual tick skipped — already ticking", regionId);
            return true;
        }

        final long generationId = gen.generationId();

        // 捕获当前 region 的 RegionizedWorldData
        final RegionizedWorldData regionData = captureRegionData(context);
        if (regionData == null) {
            LOGGER.warn("[RegionTickPool] No region data for virtual dispatch in region #{} — falling back to single-slice",
                    regionId);
            boolean fallbackCompleted = fallbackSingleSlice(context, chunkArray, generationId);
            return fallbackCompleted;
        }

        // Mili perf(P0-2): direct execute + done flags; completion is
        // already tracked by context latch (arriveSlice), CompletableFuture
        // + allOf only added allocation/wakeup overhead per tick.
        // Mili fix(review-4): done 计数收敛到 StragglerFence，超时未清零
        // 时登记栅栏挡住下一 tick 重入同一批 chunk。
        final StragglerFence fence = new StragglerFence(regionId, generationId, sliceCount);

        // 在 try 块之前获取 asyncCatcher，确保 finally 中释放
        asyncCatcherManager.acquire();
        boolean completed = true;
        try {
            // 提交所有 slice 任务
            RegionTickSlice firstSlice = null;
            int firstChunks = 0;
            for (int i = 0; i < sliceCount; i++) {
                int from = i * actualSliceSize;
                int to = Math.min(from + actualSliceSize, total);
                long[] sliceArray = java.util.Arrays.copyOfRange(chunkArray, from, to);
                RegionTickSlice slice = new RegionTickSlice(context, sliceArray, i, generationId);
                final int sliceIndex = i;
                final int chunksInSlice = to - from;

                // Mili start - perf: execute slices in parallel on SLICE_POOL.
                // Each worker installs the region context (currentTickingRegion +
                // world data + RegionDataThreadLocal via executeSliceOnCurrentThread)
                // so moonrise ownership checks see the owning region; the tick
                // thread joins via awaitTickCompletion below. First slice runs on
                // the tick thread itself to use its core too.
                if (i == 0) {
                    // defer: submit parallel slices first, then run slice 0 here
                    firstSlice = slice;
                    firstChunks = chunksInSlice;
                } else {
                    final var region = io.papermc.paper.threadedregions.TickRegionScheduler
                            .getCurrentRegion();
                    final Thread submitter = Thread.currentThread();
                    final Runnable sliceTask = () -> {
                        final Thread cur = Thread.currentThread();
                        // 内联兜底（提交被拒）在 tick 线程执行时不得覆盖/清除
                        // tick 线程自身的 region 上下文。
                        final boolean installContext = cur != submitter;
                        if (installContext
                                && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                            worker.currentTickingRegion = region;
                            worker.currentTickingWorldRegionizedData = regionData;
                            // DAG ownership: tick thread delegates this generation's
                            // slice to the worker; join before tick proceeds.
                            worker.setRegionOwnership(regionId, generationId);
                        }
                        try {
                            executeSliceOnCurrentThread(regionData, slice, sliceIndex,
                                    chunksInSlice, regionId, context, generationId, fence);
                        } catch (Throwable t) {
                            // Mili fix(review-5): worker 异常收集记录，不静默。
                            LOGGER.error("[RegionTickPool] Slice #{} worker failed for region #{}",
                                    sliceIndex, regionId, t);
                            totalErrors.incrementAndGet();
                            // 异常逃逸意味着 DAG 回调可能永远不会来，结算栅栏防卡死；
                            // 正常返回时不结算 —— executeSliceOnCurrentThread 只是
                            // 提交 DAG stage，stage 真正结束由 wireSliceCompletion 结算。
                            if (!fence.isSettled(sliceIndex)) {
                                fence.sliceDone(sliceIndex);
                            }
                        } finally {
                            if (installContext
                                    && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                worker.clearRegionOwnership();
                                worker.currentTickingRegion = null;
                                worker.currentTickingWorldRegionizedData = null;
                            }
                        }
                    };
                    try {
                        executeSlice(regionId, sliceTask);
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        // Mili fix(review-5): 提交被拒不得让 latch 永久等待；
                        // 在 tick 线程内联执行该 slice（所有权本就在 tick 线程）。
                        LOGGER.error("[RegionTickPool] Slice #{} submission rejected for region #{}; "
                                + "running inline", sliceIndex, regionId, rejected);
                        sliceTask.run();
                    }
                }
                // Mili end
            }

            if (firstSlice != null) {
                try {
                    executeSliceOnCurrentThread(regionData, firstSlice, 0, firstChunks,
                            regionId, context, generationId, fence);
                } catch (Throwable t) {
                    LOGGER.error("[RegionTickPool] Slice #0 failed for region #{}", regionId, t);
                    totalErrors.incrementAndGet();
                    if (!fence.isSettled(0)) {
                        fence.sliceDone(0);
                    }
                }
            }

            // 等待所有 slice 完成（带超时，context latch 驱动）
            completed = context.awaitTickCompletion();

            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Virtual tick timed out for region #{} (completed={}/{})",
                        regionId, context.getCompletedSlices(), context.getExpectedSlices());

                // 标记超时并进入 DRAINING
                context.checkTimeout();

                // Mili perf(P0-2): no future to cancel; fence on done flags.
                // Mili fix(review-4): 有界等待后仍未结束则登记栅栏，
                // 下一 tick 跳过该 region 直到 straggler 真正结束。
                fenceStragglerSlices(regionId, generationId, fence);
                registerStragglerFence(fence);
                // Mili end
            }

        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Virtual dispatch failed for region #{}", regionId, throwable);
            totalErrors.incrementAndGet();
            registerStragglerFence(fence);
            completed = false;
        } finally {
            asyncCatcherManager.release();
            context.endTick();
        }
        return completed;
    }

    // Mili start - fix(P1): straggler fence —— 有界等待被中断的 slice 真正终止。
    // cancel(true) 只是中断请求；这里最多再等 STRAGGLER_FENCE_NS（远小于一个 tick 周期），
    // 仍不终止则按 LATE_GENERATION 记录冲突，保证监控口径与 platform 路径一致。
    private void fenceStragglerSlices(final long regionId,
                                      final long generationId,
                                      final StragglerFence fence) {
        if (fence == null || !fence.active()) return;
        final long deadline = System.nanoTime() + STRAGGLER_FENCE_NS;
        while (System.nanoTime() < deadline) {
            if (!fence.active()) return;
            java.util.concurrent.locks.LockSupport.parkNanos(50_000L);
        }
        if (!fence.active()) return;
        fun.bm.mili.lmili.thread.runtime.conflict.ConflictDetectorHolder.get()
                .recordConflict(
                        fun.bm.mili.lmili.thread.runtime.conflict.ParallelConflictDetector.ConflictType.LATE_GENERATION,
                        regionId, generationId,
                        "virtual tick deadline exceeded, " + fence.remaining.get()
                                + " slice(s) still running after fence");
        LOGGER.warn("[RegionTickPool] Virtual tick straggler in region #{} gen={} "
                + "({} slice(s)) did not stop within {}ms fence; region fenced",
                regionId, generationId, fence.remaining.get(),
                TimeUnit.NANOSECONDS.toMillis(STRAGGLER_FENCE_NS));
    }
    // Mili end

    /**
     * Platform Thread 并行模式 —— 将 slices 分配给 worker 队列。
     *
     * <p><b>稳定性保证</b>：
     * <ul>
     *   <li>超时后进入 DRAINING 状态</li>
     *   <li>单个 slice 失败不影响其他 slice</li>
     *   <li>旧 Generation 的迟到完成不会影响新 Generation</li>
     * </ul>
     *
     * <h3>P1 Adaptive Slicing</h3>
     * <p>根据 {@link AdaptiveSlicer} 动态计算 slice 大小，
     * 目标约 2-4ms estimated work/slice。
     */
    private boolean dispatchParallelPlatform(@NotNull final RegionTickContext context, final long[] chunkArray) {
        RegionTickWorker[] workers = poolManager.getWorkers();
        if (workers == null || workers.length == 0) {
            LOGGER.warn("[RegionTickPool] No workers available for platform dispatch in region #{} — falling back to single-slice",
                    context.regionId);
            long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
            TickGeneration gen = context.tryBeginTick(1, deadline);
            if (gen != null) {
                return fallbackSingleSlice(context, chunkArray, gen.generationId());
            }
            return true;
        }

        final long regionId = context.regionId;
        int total = chunkArray.length;

        // P1: 使用 Adaptive Slicer 动态计算 slice 大小
        int dynamicSliceSize = calculateDynamicSliceSize(regionId, total);
        int actualSliceSize = Math.max(1, Math.min(sliceSize, dynamicSliceSize));

        RegionTickSlice[] slices = RegionTickSlice.fromChunkArray(context, chunkArray, actualSliceSize, 0);
        int sliceCount = slices.length;

        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(sliceCount, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} platform tick skipped — already ticking",
                    context.regionId);
            return true;
        }

        final long generationId = gen.generationId();

        // 使用正确的 generationId 重新创建 slices
        slices = RegionTickSlice.fromChunkArray(context, chunkArray, actualSliceSize, generationId);

        // P1 接入：UnifiedRuntime 在位时，slices 作为 RuntimeTask 走 work-stealing
        // worker 池（region 亲和 + 最小队列选择 + 窃取），替代固定队列贪心分发。
        // 未装配（use-unified-runtime=false）或已进入关闭序列时回退旧贪心路径。
        UnifiedRuntime unified = RegionTickPoolConfig.useUnifiedRuntime
                ? UnifiedRuntimeHolder.get() : null;
        if (unified != null && !unified.isRunning()) {
            // 修复：关闭竞争下 submit 会被立即 cancel（slice 永不 arrive），
            // 造成该 region 每 tick 空等 4s —— 直接回退旧路径
            unified = null;
        }
        // 捕获 region data（unified worker 线程同样需要 RegionDataThreadLocal 回退）。
        // 在进入 try 之前完成 fallback 判定：fallbackSingleSlice 内部已 endTick，
        // 若在 try 内 return，外层 finally 的 endTick 会二次触发（ERROR 日志噪音）。
        final RegionizedWorldData regionData;
        if (unified != null) {
            regionData = captureRegionData(context);
            if (regionData == null) {
                LOGGER.warn("[RegionTickPool] No region data for unified platform dispatch in region #{} — falling back to single-slice",
                        regionId);
                return fallbackSingleSlice(context, chunkArray, generationId);
            }
        } else {
            regionData = null;
        }
        RegionSliceTask[] unifiedTasks = unified != null ? new RegionSliceTask[slices.length] : null;
        // Mili fix(review-4): platform 路径同样登记 straggler 栅栏。
        final StragglerFence fence = new StragglerFence(regionId, generationId, sliceCount);

        boolean completed = true;
        try {
            // Mili start - fix: 与 virtual 路径同因——真实区块刻只能在 region tick 线程执行，
            // 而 UnifiedRuntime/work-stealing carrier 与 region tick 是同一批线程，提交后形成自锁。
            // 统一改为在本 tick 线程串行执行各 slice；旧的分发实现保留在 else 分支备用。
            final boolean inlineSlices = Boolean.TRUE;
            if (inlineSlices) {
                for (int i = 0; i < slices.length; i++) {
                    RegionTickSlice slice = slices[i];
                    executeSliceOnCurrentThread(regionData, slice, slice.sliceIndex, slice.size(),
                            regionId, context, generationId, fence);
                }
            } else if (unified != null) {
                for (int i = 0; i < slices.length; i++) {
                    final RegionTickSlice slice = slices[i];
                    RegionSliceTask task = new RegionSliceTask(
                            regionId, generationId, deadline,
                            RuntimeTask.TaskPriority.NORMAL,
                            () -> executeSliceOnCurrentThread(regionData, slice,
                                    slice.sliceIndex, slice.size(),
                                    regionId, context, generationId, fence));
                    unifiedTasks[i] = task;
                    unified.submit(task);
                }
            } else {
                // 贪心负载均衡分发给 workers
                int actualWorkers = Math.min(sliceCount, workers.length);
                int[] load = new int[actualWorkers];
                for (RegionTickSlice slice : slices) {
                    int minIdx = 0;
                    for (int i = 1; i < actualWorkers; i++) {
                        if (load[i] < load[minIdx]) minIdx = i;
                    }
                    workers[minIdx].submit(slice);
                    load[minIdx]++;
                }
            }

            // 等待所有 slice 完成
            completed = context.awaitTickCompletion();

            if (!completed) {
                totalTimeouts.incrementAndGet();
                LOGGER.warn("[RegionTickPool] Platform tick timed out for region #{} (completed={}/{})",
                        regionId, context.getCompletedSlices(), context.getExpectedSlices());

                // 标记超时
                context.checkTimeout();

                // P2 接入：超时意味着 DRAINING 后仍可能有工作在跑，下一 generation
                // 存在与本轮重叠的风险 —— 记入冲突检测供运维/基准观察
                fun.bm.mili.lmili.thread.runtime.conflict.ConflictDetectorHolder.get()
                        .recordConflict(fun.bm.mili.lmili.thread.runtime.conflict.ParallelConflictDetector.ConflictType.LATE_GENERATION,
                                regionId, generationId,
                                "platform tick deadline exceeded (completed="
                                        + context.getCompletedSlices() + "/" + context.getExpectedSlices() + ")");

                // Mili fix(review-4): 未结束 slice 登记栅栏，下一 tick 不重入。
                // 注：贪心 workers 分支（当前 inlineSlices 恒 true 不可达）未接
                // fence 结算，若将来启用须先补齐，否则超时后栅栏不会自动清除
                // （fail-safe 方向：宁可停 tick 也不并发写）。
                registerStragglerFence(fence);
                // unified 路径：取消仍在队列中排队的 slice（已开始的按契约视为请求）
                if (unifiedTasks != null) {
                    for (RegionSliceTask task : unifiedTasks) {
                        if (task != null && task.state() != RuntimeTask.TaskState.COMPLETED) {
                            task.cancel();
                        }
                    }
                }
            }

        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Platform dispatch failed for region #{}", regionId, throwable);
            totalErrors.incrementAndGet();
            registerStragglerFence(fence);
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * P0-2：把 executor.executeSliceStage 的 CompletionStage 连接到 slice barrier。
     * arriveSlice/failSlice 由 DAG 完成回调驱动（旧反模式是 region tick 线程同步
     * 调用），endTick 由外层调用方（dispatchSingleSlice / dispatchParallel* 的 finally）调用。
     *
     * <p>Generation 隔离由 {@link RegionTickContext#arriveSlice(long)} 内部校验
     * （currentGeneration.generationId() != 到达 generationId 时作为 late completion 丢弃）。</p>
     */
    private static void wireSliceCompletion(RegionTickContext context, long generationId,
                                            java.util.concurrent.CompletionStage<Void> stage,
                                            StragglerFence fence, int sliceIndex) {
        stage.whenComplete((result, error) -> {
            try {
                if (error != null) {
                    context.failSlice(generationId, error);
                } else {
                    context.arriveSlice(generationId);
                }
            } finally {
                // Mili fix(review-4): DAG stage 真正结束才结算栅栏计数。
                if (fence != null) {
                    fence.sliceDone(sliceIndex);
                }
            }
        });
    }

    /**
     * 捕获当前 region 的 RegionizedWorldData。
     */
    private RegionizedWorldData captureRegionData(@NotNull final RegionTickContext context) {
        try {
            net.minecraft.world.level.Level world = context.region.getData().world;
            if (world instanceof ServerLevel) {
                return world.getCurrentWorldData();
            }
        } catch (Throwable throwable) {
            LOGGER.warn("[RegionTickPool] Failed to capture region data for region #{}", context.regionId, throwable);
        }
        return null;
    }

    /**
     * 回退到单线程执行 —— 当无法获取 region data 或无可用 worker 时使用。
     *
     * <p>P0-2 重构：与 {@link #dispatchSingleSlice} 一致，使用非阻塞提交 + barrier 等待。</p>
     */
    private boolean fallbackSingleSlice(@NotNull final RegionTickContext context, final long[] chunkArray, final long generationId) {
        final StragglerFence fence = new StragglerFence(context.regionId, generationId, 1);
        boolean completed = true;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                wireSliceCompletion(context, generationId, stage, fence, 0);
            } else {
                // Mili fix(review-5/8): 无 executor 时旧实现不 arrive，
                // awaitTickCompletion 空等满超时且随机刻丢失；改为串行兜底。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{}; "
                        + "running serial random-tick fallback", context.regionId);
                serialRandomTickFallback(context, chunkArray);
                context.arriveSlice(generationId);
                fence.sliceDone(0);
            }
            completed = context.awaitTickCompletion();
            if (!completed) {
                totalTimeouts.incrementAndGet();
                context.checkTimeout();
                registerStragglerFence(fence);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Fallback single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            fence.sliceDone(0);
            completed = false;
        } finally {
            context.endTick();
        }
        return completed;
    }

    /**
     * Mili fix(review-8): executor 未注册时的串行随机刻兜底。
     *
     * <p>在当前线程（tick 线程或已安装 region 上下文的 slice worker）逐 chunk
     * 执行原版 {@code ServerLevel.tickChunk}，tickSpeed 取 gamerule
     * randomTickSpeed 与原版一致；非本 region 所有的 chunk 跳过（review-7
     * 同口径）。单 chunk 异常记录后继续，不拖垮整批。</p>
     */
    private void serialRandomTickFallback(@NotNull final RegionTickContext context,
                                          final long[] chunkArray) {
        final ServerLevel level;
        try {
            level = context.region.getData().world;
        } catch (Throwable t) {
            LOGGER.error("[RegionTickPool] Serial random-tick fallback has no level for region #{}",
                    context.regionId, t);
            return;
        }
        if (level == null) {
            return;
        }
        final int randomTickSpeed = Math.max(0,
                level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED));
        for (final long chunkPosLong : chunkArray) {
            final int chunkX = net.minecraft.world.level.ChunkPos.getX(chunkPosLong);
            final int chunkZ = net.minecraft.world.level.ChunkPos.getZ(chunkPosLong);
            if (!ca.spottedleaf.moonrise.common.util.TickThread
                    .isTickThreadFor(level, chunkX, chunkZ)) {
                continue;
            }
            final net.minecraft.world.level.chunk.LevelChunk chunk =
                    level.getChunkSource().getChunk(chunkX, chunkZ, false);
            if (chunk == null) {
                continue;
            }
            try {
                level.tickChunk(chunk, randomTickSpeed);
            } catch (Throwable t) {
                LOGGER.error("[RegionTickPool] Serial fallback tickChunk failed at [{}, {}] "
                        + "in region #{}", chunkX, chunkZ, context.regionId, t);
                totalErrors.incrementAndGet();
            }
        }
    }

    /**
     * 在当前线程执行一个 slice —— virtual（CompletableFuture）与 unified（RuntimeTask）
     * 两条路径共用的执行体（P1 接入时从 virtual 的内联 lambda 收敛而来）。
     *
     * <p>职责：设置 RegionDataThreadLocal → 提交 DAG → 由完成回调驱动 slice barrier；
     * failSlice 与 arriveSlice 互斥登记（generation 计数恰好一次）。</p>
     */
    private void executeSliceOnCurrentThread(final RegionizedWorldData regionData,
                                             final RegionTickSlice slice,
                                             final int sliceIndex,
                                             final int chunksInSlice,
                                             final long regionId,
                                             @NotNull final RegionTickContext context,
                                             final long generationId,
                                             final StragglerFence fence) {
        // 在 worker/虚拟线程中设置 region data 回退
        RegionDataThreadLocal.setCurrent(regionData);
        long sliceStartNanos = System.nanoTime();
        CompletionStage<Void> sliceStage = null;
        // 修复：failSlice 已 markTaskCompleted + countDown，finally 再 arriveSlice
        // 会让本 generation 被登记两次 → completedTasks 提前达到 expectedTasks，
        // barrier 在本轮仍有 slice 执行时就放行，下一 tick 与上一轮并发写 chunk。
        boolean arrived = false;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                // P0-2：非阻塞提交；返回 CompletionStage 表示 DAG 完成（成功/失败/取消）。
                sliceStage = executor.executeSliceStage(null, slice, context);
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] slice #{} failed for region #{}",
                    sliceIndex, regionId, throwable);
            context.failSlice(generationId, throwable);
            arrived = true;
        } finally {
            RegionDataThreadLocal.clear();
            // P1: 记录 slice 执行时间用于 Adaptive Slicing
            long sliceElapsedNanos = System.nanoTime() - sliceStartNanos;
            recordSliceExecution(regionId, chunksInSlice, sliceElapsedNanos);
            // P0-2：arriveSlice 由 DAG 完成回调（wireSliceCompletion）驱动，
            // 保证在 DAG 真正完成时才发生（generation 隔离）。
            if (arrived) {
                // 已在 catch 中通过 failSlice 结算，禁止重复登记
                if (fence != null) {
                    fence.sliceDone(sliceIndex);
                }
            } else if (sliceStage != null) {
                wireSliceCompletion(context, generationId, sliceStage, fence, sliceIndex);
            } else {
                // Mili fix(review-8): 没有执行器可用 → 串行兜底随机刻后登记到达，
                // 不再整 slice 静默丢失。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{} "
                        + "slice #{}; running serial random-tick fallback", regionId, sliceIndex);
                serialRandomTickFallback(context, slice.chunkPositions);
                context.arriveSlice(generationId);
                if (fence != null) {
                    fence.sliceDone(sliceIndex);
                }
            }
        }
    }

    /**
     * 취销 region —— 清理 pending 状態与 region 统计。
     */
    public void unregister(long regionId) {
        // Mili fix(review-4/8/14): 清理 straggler 栅栏与随机刻 claim，
        // 避免 region 注销后状态残留（旧 pendingChunkFutures 从未被写入，
        // 是死字段，已删除；pending 数改报公平队列在飞/排队 slice 数）。
        STRAGGLER_FENCES.remove(regionId);
        RANDOM_TICK_CLAIMS.remove(regionId);
        // R4-修复: 清理 Adaptive Slicer 统计（region 已销毁，无需保留其 slice 历史）
        regionSlicers.remove(regionId);
        // Mili start - fix: 清理零完成熔断器状态
        zeroCompleteTrackers.remove(regionId);
    }

    /**
     * 获取 pending chunk tick 数量。
     */
    public int getPendingChunkTickCount() {
        return ((FairSliceExecutor) SLICE_POOL).pendingCount() + STRAGGLER_FENCES.size();
    }

    /**
     * 获取总超时次数。
     */
    public int getTotalTimeouts() {
        return totalTimeouts.get();
    }

    // ---- P1: Adaptive Slicing 支持 ----

    /**
     * 获取指定 Region 的 AdaptiveSlicer。
     */
    public AdaptiveSlicer.RegionAdaptiveSlicer getRegionSlicer(long regionId) {
        return regionSlicers.computeIfAbsent(regionId,
                id -> new AdaptiveSlicer.RegionAdaptiveSlicer(id, 0.1));
    }

    /**
     * 计算动态 slice 大小（基于历史执行时间）。
     *
     * @param regionId     Region ID
     * @param totalChunks  总 chunk 数
     * @return 推荐的每个 slice 的 chunk 数量
     */
    public int calculateDynamicSliceSize(long regionId, int totalChunks) {
        // P1 接入：UnifiedRuntime 在位时，用"每 region 成本预测（EWMA）+ 自适应切片"
        // 统一计算 —— 预测器由 recordSliceExecution 持续喂数据，随负载自我校准。
        // 未装配时回退本地 RegionAdaptiveSlicer 启发式。
        UnifiedRuntime unified = UnifiedRuntimeHolder.get();
        if (unified != null) {
            AdaptiveSlicer.SlicePlan plan = unified.calculateSlicePlan(regionId, totalChunks);
            if (plan != null && plan.chunksPerSlice > 0) {
                return plan.chunksPerSlice;
            }
        }
        AdaptiveSlicer.RegionAdaptiveSlicer slicer = getRegionSlicer(regionId);
        return slicer.getChunksPerSlice();
    }

    /**
     * 记录一次 slice 的执行时间，用于更新预测。
     *
     * @param regionId        Region ID
     * @param chunksInSlice   本次 slice 包含的 chunk 数
     * @param executionNanos  实际执行时间（纳秒）
     */
    public void recordSliceExecution(long regionId, int chunksInSlice, long executionNanos) {
        AdaptiveSlicer.RegionAdaptiveSlicer slicer = getRegionSlicer(regionId);
        slicer.recordSliceExecution(chunksInSlice, executionNanos / 1_000_000.0);
        // P1 接入：同步喂给 UnifiedRuntime 的 per-region 成本预测器 ——
        // 这是自适应切片学习的数据源；不接入则 calculateSlicePlan 永远拿到冷启动预测
        UnifiedRuntime unified = UnifiedRuntimeHolder.get();
        if (unified != null) {
            unified.recordSliceExecution(regionId, chunksInSlice, executionNanos);
        }
    }

    // ---- Mili start - fix: 零完成降级熔断 ----

    /**
     * 该 region 是否应降级为单 slice 执行。
     */
    private boolean isDegraded(final long regionId) {
        final ZeroCompleteTracker tracker = zeroCompleteTrackers.get(regionId);
        return tracker != null && tracker.shouldDegrade();
    }

    /**
     * 更新零完成计数（有任何完成即清零）。
     */
    private void updateZeroCompleteTracker(final long regionId, final boolean zeroComplete) {
        if (regionId < 0L) return;
        zeroCompleteTrackers
                .computeIfAbsent(regionId, id -> new ZeroCompleteTracker())
                .record(zeroComplete);
    }

    /**
     * 连续零完成计数器。
     */
    private static final class ZeroCompleteTracker {
        private final AtomicInteger consecutiveZero = new AtomicInteger(0);

        void record(final boolean zeroComplete) {
            if (zeroComplete) {
                consecutiveZero.incrementAndGet();
            } else {
                consecutiveZero.set(0);
            }
        }

        boolean shouldDegrade() {
            return consecutiveZero.get() >= ZERO_COMPLETE_DEGRADE_THRESHOLD;
        }
    }
    // Mili end
}
