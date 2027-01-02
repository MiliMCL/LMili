package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.RegionTickPoolConfig;
import fun.bm.mili.lmili.thread.runtime.AdaptiveSlicer;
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
 * <p>region 内 chunk 并行恒开，根据区域 chunk 数量决定执行策略：
 * <ul>
 *   <li>chunk 数低于 parallelismThreshold：单线程同步执行（无调度开销）</li>
 *   <li>virtual 模式：多 virtual thread 并行执行 slices</li>
 *   <li>platform 模式：分发给 worker 队列执行</li>
 * </ul>
 * 连续零完成的 region 会临时降级为单 slice（内部安全回退，非配置开关）。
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
    // Mili fix(review2-5): 池尺寸读 worker-count 配置（静态初始化时读取；
    // workerCount<=0 时 getWorkerCount 回退 cores-1，最小 2，上限见配置 clamp）。
    // 注意：若本类在配置加载完成前被初始化，读到的是默认值，之后改
    // worker-count 需重启生效（配置已标 HotReloadUnsupported）。
    // per-region 上限：max-workers-per-region 不作用于本池 —— 单 region
    // 可提交的 slice 数不受其限制，多 region 公平性由 FairSliceExecutor
    // 轮转保证（在飞总数 <= SLICE_WORKERS）；该配置仅约束旧 platform
    // worker 分配路径，语义见 RegionTickPoolConfig 注释。
    public static final int SLICE_WORKERS = RegionTickPoolConfig.getWorkerCount();
    // Mili perf: virtual threads everywhere (user directive). Slice
    // tasks run on virtual threads; the FairSliceExecutor in-flight
    // cap is raised well past the old platform worker count so many
    // regions' slices are resident at once and blocking waits
    // (locks, latches, chunk loads) unmount instead of pinning a
    // scarce platform worker. Carrier parallelism still bounds CPU.
    // Region context for virtual workers is installed by PooledTask
    // via RegionDataThreadLocal (see TickRegionScheduler fallback);
    // per-worker caches moved to shared striped tables in
    // SpawnIncrementalState so cross-tick reuse survives per-task
    // threads. Kill switch: -Dlmili.slice.virtual=false restores the
    // platform MiliTickThread pool.
    public static final boolean SLICE_VIRTUAL =
            !"false".equalsIgnoreCase(System.getProperty("lmili.slice.virtual", "true"));
    /** Effective slice parallelism: virtual mode cuts far finer. */
    public static final int SLICE_PARALLELISM =
            SLICE_VIRTUAL ? Math.max(16, SLICE_WORKERS * 8) : SLICE_WORKERS;
    public static final java.util.concurrent.ExecutorService SLICE_POOL =
            new FairSliceExecutor(
                    SLICE_VIRTUAL
                            ? java.util.concurrent.Executors.newThreadPerTaskExecutor(
                                    Thread.ofVirtual().name("MiliSliceVirtual-", 0L).factory())
                            : java.util.concurrent.Executors.newFixedThreadPool(SLICE_WORKERS, new java.util.concurrent.ThreadFactory() {
                                private final java.util.concurrent.atomic.AtomicInteger seq =
                                        new java.util.concurrent.atomic.AtomicInteger();
                                @Override
                                public Thread newThread(@NotNull final Runnable r) {
                                    return new fun.bm.mili.lmili.thread.scheduler.MiliTickThread(
                                            r, "MiliSliceWorker-" + seq.getAndIncrement());
                                }
                            }),
                    SLICE_VIRTUAL ? Math.max(64, SLICE_WORKERS * 32) : SLICE_WORKERS);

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
     *
     * <h3>perf(lock-free): 去掉全局锁</h3>
     * <p>上一版全部状态（queues HashMap / rotation / running / shutdown）
     * 由一把全局 monitor 保护：每次提交、每次完成回调、每次
     * {@link #pendingCount()} 都要抢同一把锁，pendingCount 还在锁内遍历
     * 全部 region 队列求和。spark 实测（tick4+slice2，50→100 region）：
     * ObjectMonitor::enter 每 region-tick 0.14→0.98ms（7 倍），
     * pendingCount tick 侧 7.4s→27.0s，executeForRegion 24.1s→61.0s ——
     * region 数翻倍时锁竞争超线性放大，成为多 region 扩展瓶颈。本版改为：</p>
     * <ul>
     *   <li>per-region 队列：{@link ConcurrentHashMap} 按 regionId 分桶，
     *       每桶一把只护住本桶 ArrayDeque 与 inRotation/retired 两个
     *       bool 的短临界区（offer/poll/置位，不含 pool.execute 与任务
     *       执行）。不同 region 的提交/完成/help 互不阻塞；同 region
     *       本就由其 tick 线程串行提交。</li>
     *   <li>并发轮转：{@link ConcurrentLinkedQueue} 存 regionId，
     *       inRotation 标志保证每个 region 至多一个轮转条目在途
     *       （置位与 offer 在桶锁内完成，pump 消费条目后在桶锁内清位，
     *       故条目在途 ⇒ inRotation 必为 true）。</li>
     *   <li>原子计数：running（槽位 CAS 抢占）、queued（排队数）、
     *       pending（在飞+排队，{@link #pendingCount()} O(1) 读，
     *       控制器每 region 每 tick 调用不再持锁遍历）。</li>
     *   <li>提交/完成回调不再全串行：提交 = 桶内 offer + pump 尝试；
     *       完成 = 原子递减 + pump 尝试。pump 并发执行时至多
     *       maxRunning 个槽位被 CAS 抢占，轮转条目被并发 poll 的
     *       派发顺序相对严格串行轮转至多有界重排（每个条目仍只派
     *       一个 slice、派完仍排队尾），region 份额语义不变。</li>
     * </ul>
     *
     * <h3>pending 语义（与旧版逐路径对齐）</h3>
     * <p>pending = 已接受且尚未被「认领结算」的任务数 = 排队中 +
     * 在 pool 上运行中。认领点即递减点：help-run poll 时、池拒绝
     * 内联认领时、shutdown/shutdownNow 排空认领时递减（这些任务在
     * tick/提交线程或关停结算中执行期间不计 pending，与旧版队列
     * 摘除后不计一致）；pool 任务在 wrapper finally 递减（运行期间
     * 计入，与旧版 running 一致）。FutureTask 取消不单独递减：
     * 排队中取消的任务仍占队列直到被派发、run() 空转后由 wrapper
     * finally 结算，与旧版一致。提交被拒抛 RejectedExecutionException
     * 的任务从未计入（或已回滚）。</p>
     *
     * <h3>不丢任务 / 不重复 / 不漂移</h3>
     * <ul>
     *   <li>每个任务恰好被一个认领者拿走：pump、help、shutdown 排空、
     *       提交者自撤（关停竞态）四条路径都在桶锁内 poll/remove
     *       同一个 Node，互斥。</li>
     *   <li>pool 任务计数结算由 PooledTask 的 settled CAS 恰好一次：
     *       正常完成走 finally；shutdownNow 把 pool 内排队 wrapper
     *       退回时走 settleFromShutdownNow 补递减（旧版此处 running
     *       永不递减、pending 关停后虚高，本版修复）。</li>
     *   <li>lost-wakeup：提交 offer 后必 pump、完成递减后必 pump、
     *       pump 派发后循环续抢槽位；pump 抢到槽位却 poll 不到条目
     *       时释放槽位返回 —— 此时排队任务要么条目已被另一 pump
     *       认领（它会派发并续抢）、要么提交者尚在 offer 前（它
     *       offer 后会 pump），不存在「有排队、有空槽、无人 pump」
     *       的静止态。help 认领后若见空槽也补一次 pump。</li>
     *   <li>region 队列排空即退役（retired 置位 + 条件 remove），
     *       持有旧桶引用的提交者在桶锁内见 retired 后换新桶重试，
     *       不会把任务塞进已摘除的桶；help 排空留下的过期轮转条目
     *       由下一次 pump 识别为空转丢弃（不占槽位、不占份额）。</li>
     * </ul>
     */
    static final class FairSliceExecutor extends java.util.concurrent.AbstractExecutorService {
        private final java.util.concurrent.ExecutorService pool;
        private final int maxRunning;
        private final ConcurrentHashMap<Long, RegionQueue> queues = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<Long> rotation = new ConcurrentLinkedQueue<>();
        /** 在 pool 上运行（已抢槽位未结算）的任务数，上限 maxRunning。 */
        private final AtomicInteger running = new AtomicInteger();
        /** 各 region 队列中排队未认领的任务总数。 */
        private final AtomicInteger queued = new AtomicInteger();
        /** running + queued 的原子镜像，pendingCount() O(1) 读它。 */
        private final AtomicInteger pending = new AtomicInteger();
        private volatile boolean shutdown;
        /**
         * Pump coalescing: at most one thread runs the dispatch
         * loop; concurrent pump() callers (burst submissions /
         * completions from many region threads) return at once
         * and the active pumper rechecks queued/running after
         * clearing the guard, so no wakeup is lost (see pump()).
         * Each pool.execute signals a slice worker
         * (pthread_cond_signal in spark); coalescing bounds
         * dispatch signalling to the free-slot count per burst
         * instead of one pump attempt per submitted/completed
         * task.
         */
        private final java.util.concurrent.atomic.AtomicBoolean pumping =
                new java.util.concurrent.atomic.AtomicBoolean();

        // ---- 低开销计数（LongAdder 分片累加，stats 读取时才 sum）----
        // 静止态恒等式：submissions = poolCompleted + inlineSettlements
        //   + helpSettlements + drainedSettlements + shutdownNowReturned
        //   + pending。计数漂移时对账即可定位是哪条路径漏配对。
        private final java.util.concurrent.atomic.LongAdder submissions =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder directDispatches =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder queuedSubmissions =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder rotationDispatches =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder poolCompleted =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder inlineSettlements =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder helpSettlements =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder helpMisses =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder helpAnySettlements =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder drainedSettlements =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder shutdownNowReturned =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder rejectedSubmissions =
                new java.util.concurrent.atomic.LongAdder();
        /** pump 抢到槽位却无轮转条目可派（空转尝试，无锁等待的对照指标）。 */
        private final java.util.concurrent.atomic.LongAdder rotationEmptyPolls =
                new java.util.concurrent.atomic.LongAdder();
        /** help/shutdown 排空后残留的过期轮转条目被 pump 丢弃次数。 */
        private final java.util.concurrent.atomic.LongAdder staleRotationEntries =
                new java.util.concurrent.atomic.LongAdder();
        /** 槽位 CAS 失败重试次数（替代旧锁等待的争抢度量）。 */
        private final java.util.concurrent.atomic.LongAdder slotClaimRetries =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder queuesCreated =
                new java.util.concurrent.atomic.LongAdder();
        private final java.util.concurrent.atomic.LongAdder queuesRetired =
                new java.util.concurrent.atomic.LongAdder();
        private final AtomicInteger pendingPeak = new AtomicInteger();
        private final AtomicInteger queuedPeak = new AtomicInteger();

        /** 队列节点：每提交一个唯一对象，关停自撤按身份 remove，不受任务 equals 影响。 */
        private static final class Node {
            final Runnable task;
            /**
             * Marker retained from the disabled help-any experiment
             * (see helpRunAnyQueued); never acted on. Tasks still
             * install their own region context on slice workers.
             */
            final boolean helpable;
            /** Region captured on the submitting thread (virtual workers). */
            final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<
                    io.papermc.paper.threadedregions.TickRegions.TickRegionData,
                    io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region;

            Node(final Runnable task, final boolean helpable,
                    final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<
                            io.papermc.paper.threadedregions.TickRegions.TickRegionData,
                            io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region) {
                this.task = task;
                this.helpable = helpable;
                this.region = region;
            }
        }

        /**
         * per-region 队列。tasks/inRotation/retired 只在 synchronized(this)
         * 内访问，临界区只做 offer/poll/置位与 rotation.offer（无阻塞
         * CAS），绝不含 pool.execute 与任务执行。
         */
        private static final class RegionQueue {
            final java.util.ArrayDeque<Node> tasks = new java.util.ArrayDeque<>();
            /** 已有轮转条目在途（条目被 pump poll 后由 pump 在锁内清位）。 */
            boolean inRotation;
            /** 已排空退役：新提交须换新桶，防任务塞进已摘除队列。 */
            boolean retired;
        }

        /**
         * pool 上运行的任务 wrapper：计数结算恰好一次（settled CAS）。
         * 正常路径 finally 结算并 pump 续派；shutdownNow 退回 pool 内
         * 排队 wrapper 时由 settleFromShutdownNow 补结算，避免 pending
         * 与 running 在关停后永久虚高。
         */
        private io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<
                io.papermc.paper.threadedregions.TickRegions.TickRegionData,
                io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData>
                captureRegion(final long regionId) {
            try {
                final var region = io.papermc.paper.threadedregions.TickRegionScheduler
                        .getCurrentRegion();
                return region != null && region.id == regionId ? region : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private final class PooledTask implements Runnable {
            private final Runnable task;
            private final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<
                    io.papermc.paper.threadedregions.TickRegions.TickRegionData,
                    io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region;
            private final java.util.concurrent.atomic.AtomicBoolean settled =
                    new java.util.concurrent.atomic.AtomicBoolean();

            PooledTask(final Runnable task,
                    final io.papermc.paper.threadedregions.ThreadedRegionizer.ThreadedRegion<
                            io.papermc.paper.threadedregions.TickRegions.TickRegionData,
                            io.papermc.paper.threadedregions.TickRegions.TickRegionSectionData> region) {
                this.task = task;
                this.region = region;
            }

            @Override
            public void run() {
                final var prevRegion = RegionDataThreadLocal.getCurrentRegion();
                final var prevData = RegionDataThreadLocal.getCurrent();
                if (this.region != null) {
                    // Virtual workers are not TickThreads: install region
                    // AND world data so moonrise isTickThreadFor /
                    // ensureTickThread (via getCurrentRegion) and
                    // getCurrentRegionizedWorldData both pass.
                    RegionDataThreadLocal.setCurrentRegion(this.region);
                    RegionDataThreadLocal.setCurrent(
                            this.region.regioniser.world.worldRegionData.get());
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    // Mili fix(review-5): worker 异常不得静默吞掉。
                    // FutureTask 自行捕获异常，这里只兜裸 Runnable。
                    LOGGER.error("[RegionTickPool] Slice worker task failed", t);
                } finally {
                    RegionDataThreadLocal.setCurrentRegion(prevRegion);
                    RegionDataThreadLocal.setCurrent(prevData);
                    if (settled.compareAndSet(false, true)) {
                        pending.decrementAndGet();
                        poolCompleted.increment();
                        running.decrementAndGet();
                        pump();
                    }
                }
            }

            void settleFromShutdownNow() {
                if (settled.compareAndSet(false, true)) {
                    pending.decrementAndGet();
                    shutdownNowReturned.increment();
                    running.decrementAndGet();
                }
            }
        }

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
            executeForRegion(regionId, task, false);
        }

        void executeForRegion(final long regionId, @NotNull final Runnable task,
                              final boolean helpable) {
            if (shutdown) {
                rejectedSubmissions.increment();
                throw new java.util.concurrent.RejectedExecutionException(
                        "SLICE_POOL is shut down");
            }
            // perf round5 direct-dispatch fast path, lock-free edition:
            // nobody queued + a free slot => dispatch straight to the
            // pool, skipping queue alloc + rotation. queued is re-read
            // after claiming the slot so a task that queued concurrently
            // is not jumped (only a submission still in flight at the
            // re-read can be overtaken, which has no defined order).
            if (queued.get() == 0 && tryClaimSlot()) {
                if (queued.get() == 0 && !shutdown) {
                    incrementPending();
                    submissions.increment();
                    try {
                        pool.execute(new PooledTask(task, captureRegion(regionId)));
                        directDispatches.increment();
                        return;
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        running.decrementAndGet();
                        pending.decrementAndGet();
                        submissions.add(-1L);
                        LOGGER.error("[RegionTickPool] Slice pool rejected task for region #{}; "
                                + "running inline on submitting thread", regionId, rejected);
                        // Fall through to the queued path exactly as the
                        // locked version did: it re-checks shutdown
                        // (throwing to the caller's inline fallback) or
                        // enqueues and pumps (reject => inline there).
                    }
                } else {
                    running.decrementAndGet();
                    if (shutdown) {
                        rejectedSubmissions.increment();
                        throw new java.util.concurrent.RejectedExecutionException(
                                "SLICE_POOL is shut down");
                    }
                }
            }
            enqueueAndPump(regionId, task, helpable);
        }

        private void enqueueAndPump(final long regionId, @NotNull final Runnable task,
                                    final boolean helpable) {
            final Node node = new Node(task, helpable, captureRegion(regionId));
            RegionQueue queue = null;
            while (true) {
                queue = queues.get(regionId);
                if (queue == null) {
                    final RegionQueue created = new RegionQueue();
                    final RegionQueue previous = queues.putIfAbsent(regionId, created);
                    if (previous == null) {
                        queue = created;
                        queuesCreated.increment();
                    } else {
                        queue = previous;
                    }
                }
                synchronized (queue) {
                    if (queue.retired) {
                        // 桶已排空退役（可能仍挂在 map 上待摘除）：
                        // 摘除后换新桶重试，绝不塞进已退役队列。
                        queues.remove(regionId, queue);
                        continue;
                    }
                    if (shutdown) {
                        rejectedSubmissions.increment();
                        throw new java.util.concurrent.RejectedExecutionException(
                                "SLICE_POOL is shut down");
                    }
                    queue.tasks.addLast(node);
                    incrementPending();
                    incrementQueued();
                    submissions.increment();
                    queuedSubmissions.increment();
                    if (!queue.inRotation) {
                        queue.inRotation = true;
                        // offer 在桶锁内：条目可见性与 inRotation 置位
                        // 对 pump 的清位原子，杜绝重复条目与条目丢失。
                        rotation.offer(regionId);
                    }
                }
                break;
            }
            if (shutdown) {
                // 关停竞态：入队后 shutdown 才置位。排空可能已越过本桶
                // （弱一致迭代未见新桶），此时自撤节点并抛回调用方内联
                // 结算（全部提交方都 catch Rejected 后内联，见 chunk/
                // entity/spawn 提交点）；撤不掉说明已被 pump/help/排空
                // 认领，任务必在那条路径结算，正常返回。
                final boolean retracted;
                synchronized (queue) {
                    retracted = queue.tasks.remove(node);
                }
                if (retracted) {
                    queued.decrementAndGet();
                    pending.decrementAndGet();
                    submissions.add(-1L);
                    queuedSubmissions.add(-1L);
                    rejectedSubmissions.increment();
                    throw new java.util.concurrent.RejectedExecutionException(
                            "SLICE_POOL is shut down");
                }
                return;
            }
            pump();
        }

        /**
         * Batch submission: enqueue every task under one bucket
         * lock with one rotation offer and one pump, instead of
         * lock + rotation + pump (and a worker signal attempt)
         * per task. Fairness is unchanged: the region still
         * gets one rotation entry and pump still dispatches one
         * slice per rotation turn, at most maxRunning in flight.
         *
         * @return tasks the caller must run inline (pool shut
         *         down before/while enqueueing and the node was
         *         retracted unclaimed); empty on full acceptance.
         *         Claimed tasks are never returned, so no task
         *         runs twice.
         */
        java.util.List<Runnable> executeBatchForRegion(final long regionId,
                @NotNull final java.util.List<Runnable> tasks,
                final boolean helpable) {
            if (tasks.isEmpty()) {
                return java.util.List.of();
            }
            if (shutdown) {
                rejectedSubmissions.add(tasks.size());
                return tasks;
            }
            final java.util.List<Node> nodes =
                    new java.util.ArrayList<>(tasks.size());
            for (final Runnable task : tasks) {
                nodes.add(new Node(task, helpable, captureRegion(regionId)));
            }
            RegionQueue queue = null;
            while (true) {
                queue = queues.get(regionId);
                if (queue == null) {
                    final RegionQueue created = new RegionQueue();
                    final RegionQueue previous = queues.putIfAbsent(regionId, created);
                    if (previous == null) {
                        queue = created;
                        queuesCreated.increment();
                    } else {
                        queue = previous;
                    }
                }
                synchronized (queue) {
                    if (queue.retired) {
                        queues.remove(regionId, queue);
                        continue;
                    }
                    if (shutdown) {
                        rejectedSubmissions.add(tasks.size());
                        return tasks;
                    }
                    for (final Node node : nodes) {
                        queue.tasks.addLast(node);
                        incrementPending();
                        incrementQueued();
                    }
                    submissions.add(tasks.size());
                    queuedSubmissions.add(tasks.size());
                    if (!queue.inRotation) {
                        queue.inRotation = true;
                        rotation.offer(regionId);
                    }
                }
                break;
            }
            if (shutdown) {
                // Shutdown race, same contract as enqueueAndPump:
                // retract still-queued nodes for caller-inline
                // settlement; claimed nodes settle on their path.
                final java.util.List<Runnable> retracted =
                        new java.util.ArrayList<>();
                synchronized (queue) {
                    for (final Node node : nodes) {
                        if (queue.tasks.remove(node)) {
                            retracted.add(node.task);
                        }
                    }
                }
                if (!retracted.isEmpty()) {
                    queued.addAndGet(-retracted.size());
                    pending.addAndGet(-retracted.size());
                    submissions.add(-retracted.size());
                    queuedSubmissions.add(-retracted.size());
                    rejectedSubmissions.add(retracted.size());
                }
                return retracted;
            }
            pump();
            return java.util.List.of();
        }

        /** CAS 抢一个在飞槽位；满员直接返回 false 不自旋。 */
        private boolean tryClaimSlot() {
            while (true) {
                final int current = running.get();
                if (current >= maxRunning) {
                    return false;
                }
                if (running.compareAndSet(current, current + 1)) {
                    return true;
                }
                slotClaimRetries.increment();
            }
        }

        /**
         * 轮转派发：抢槽位 → poll 轮转条目 → 桶内认领一个任务 →
         * 仍有排队则条目回队尾 → 派 pool。派发/丢弃过期条目后循环
         * 续抢，直到满员或无条目。并发 pump 之间靠槽位 CAS 与条目
         * poll 互斥，无全局锁；pool.execute 与内联执行都在桶锁外
         * （review2-8：任务可能反过来提交/等待本执行器）。
         */
        private void pump() {
            // Coalesced entry (see pumping): one active dispatch
            // loop serves every concurrent caller. Lost-wakeup
            // proof: a caller that fails the CAS enqueued (or
            // freed a slot) before its pump attempt, so the
            // active pumper's post-clear recheck below observes
            // queued > 0 with a free slot and loops; a caller
            // arriving after the recheck wins the CAS itself.
            while (true) {
                if (!pumping.compareAndSet(false, true)) {
                    return;
                }
                try {
                    pumpLoop();
                } finally {
                    pumping.set(false);
                }
                if (queued.get() == 0 || running.get() >= maxRunning) {
                    return;
                }
            }
        }

        private void pumpLoop() {
            while (true) {
                if (!tryClaimSlot()) {
                    return;
                }
                final Long regionId = rotation.poll();
                if (regionId == null) {
                    running.decrementAndGet();
                    rotationEmptyPolls.increment();
                    return;
                }
                final RegionQueue queue = queues.get(regionId);
                Node node = null;
                if (queue != null) {
                    boolean retire = false;
                    synchronized (queue) {
                        queue.inRotation = false;
                        node = queue.tasks.pollFirst();
                        if (node != null) {
                            queued.decrementAndGet();
                        }
                        if (!queue.tasks.isEmpty()) {
                            queue.inRotation = true;
                            rotation.offer(regionId);
                        } else if (!queue.retired) {
                            // 排空即退役：持有旧引用的提交者见 retired
                            // 后换新桶；map 条件摘除只摘本桶。
                            queue.retired = true;
                            retire = true;
                        }
                    }
                    if (retire) {
                        queues.remove(regionId, queue);
                        queuesRetired.increment();
                    }
                }
                if (node == null) {
                    // 过期条目：队列已被 help 排空或 shutdown 摘除。
                    // 不占份额，释放槽位继续看下一个条目。
                    staleRotationEntries.increment();
                    running.decrementAndGet();
                    continue;
                }
                rotationDispatches.increment();
                try {
                    pool.execute(new PooledTask(node.task, node.region));
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // 拒绝时内联执行，避免调用方 latch 永久等待
                    // （review-5）；认领点已结算计数，执行在锁外
                    // （review2-8）。槽位释放后循环续派其余排队任务。
                    running.decrementAndGet();
                    pending.decrementAndGet();
                    inlineSettlements.increment();
                    LOGGER.error("[RegionTickPool] Slice pool rejected task for region #{}; "
                            + "running inline on submitting thread", regionId, rejected);
                    runInline(node.task);
                }
            }
        }

        private void runInline(final Runnable task) {
            try {
                task.run();
            } catch (Throwable t) {
                LOGGER.error("[RegionTickPool] Inline slice task failed", t);
            }
        }

        private void incrementPending() {
            final int current = pending.incrementAndGet();
            if (current > pendingPeak.get()) {
                pendingPeak.accumulateAndGet(current, Math::max);
            }
        }

        private void incrementQueued() {
            final int current = queued.incrementAndGet();
            if (current > queuedPeak.get()) {
                queuedPeak.accumulateAndGet(current, Math::max);
            }
        }

        /**
         * Mili perf(load-balance): 调用方（region tick 线程）帮跑本
         * region 队列里排队的一个任务。
         *
         * <p>背景：slice 固定分区 + 屏障下，tick 线程只跑 slice 0，
         * 跑完就进 await 干等 worker（spark：tick 线程约四成时间在
         * 等待、worker 约 55% 忙）。队列里还排着本 region 的 slice
         * 时，tick 线程与其干等不如自己帮跑一个。</p>
         *
         * <p>被 poll 的任务原本只排队、未计入 {@code running}，在
         * 调用方线程执行不占 pool 槽位。帮跑只用 tick 线程自己的核，
         * 不挤占其它 region 的轮转份额，反而减少本 region 排队量，
         * 公平性不受影响。认领在桶锁内 poll（与 pump/排空互斥，恰好
         * 一个认领者），执行在锁外（同 review2-8 口径）：任务可能反
         * 过来提交/等待本执行器，持锁执行会堵住本 region 的提交与
         * 完成回调。异常只记录不抛出，结算仍由任务自身的
         * fence/latch 路径完成。</p>
         *
         * <p>与旧版差异：帮跑排空队列时不摘除轮转条目（并发队列
         * remove 是 O(n) 扫描，help 是 tick 线程热路径）；残留条目
         * 由下一次 pump 识别为空转丢弃，不占槽位与份额。认领后若
         * 见空槽补一次 pump（lost-wakeup 兜底 + 空槽利用）。</p>
         *
         * @return true 表示帮跑了一个排队任务；队列不存在/为空返回 false
         */
        boolean helpRunQueued(final long regionId) {
            final RegionQueue queue = queues.get(regionId);
            if (queue == null) {
                helpMisses.increment();
                return false;
            }
            final Node node;
            synchronized (queue) {
                node = queue.tasks.pollFirst();
                if (node != null) {
                    queued.decrementAndGet();
                    pending.decrementAndGet();
                    helpSettlements.increment();
                }
            }
            if (node == null) {
                helpMisses.increment();
                return false;
            }
            if (running.get() < maxRunning) {
                pump();
            }
            try {
                node.task.run();
            } catch (Throwable t) {
                LOGGER.error("[RegionTickPool] Helped queued task failed for region #{}",
                        regionId, t);
            }
            return true;
        }

        /**
         * DISABLED: help-running another region's queued task on a
         * foreign MiliTickThread crashes with DAG ownership
         * violation ("does not own region #N", 1efef67f and
         * 2f37cc9e) despite the context-install path. The gain does
         * not justify the risk: waiting threads park instead.
         * Kept as a stub returning false; the helpable marker is
         * retained but never acted on. Do not re-enable without
         * proving DAG ownership transfer on a foreign tick thread.
         *
         * @return always false
         */
        boolean helpRunAnyQueued() {
            return false;
        }

        /**
         * 在飞+排队数，O(1) 原子读（旧版持全局锁遍历全部 region
         * 队列求和，控制器每 region 每 tick 调用是锁竞争主源之一）。
         * clamp 到非负防控制器被瞬时负值误导；原始值见 stats 快照，
         * 漂移对账不被 clamp 掩盖。
         */
        int pendingCount() {
            return Math.max(0, pending.get());
        }

        int queuedCount() {
            return Math.max(0, queued.get());
        }

        int runningCount() {
            return Math.max(0, running.get());
        }

        /** 计数快照（stats 日志/诊断用，低频调用才 sum LongAdder）。 */
        String statsSnapshot() {
            return "pending=" + pending.get()
                    + " queued=" + queued.get()
                    + " running=" + running.get()
                    + " pending_peak=" + pendingPeak.get()
                    + " queued_peak=" + queuedPeak.get()
                    + " submissions=" + submissions.sum()
                    + " direct=" + directDispatches.sum()
                    + " queued_submissions=" + queuedSubmissions.sum()
                    + " rotation_dispatches=" + rotationDispatches.sum()
                    + " pool_completed=" + poolCompleted.sum()
                    + " inline=" + inlineSettlements.sum()
                    + " help=" + helpSettlements.sum()
                    + " help_misses=" + helpMisses.sum()
                    + " help_any=" + helpAnySettlements.sum()
                    + " drained=" + drainedSettlements.sum()
                    + " shutdown_now_returned=" + shutdownNowReturned.sum()
                    + " rejected=" + rejectedSubmissions.sum()
                    + " rotation_empty_polls=" + rotationEmptyPolls.sum()
                    + " stale_rotation=" + staleRotationEntries.sum()
                    + " slot_claim_retries=" + slotClaimRetries.sum()
                    + " queues_created=" + queuesCreated.sum()
                    + " queues_retired=" + queuesRetired.sum()
                    + " queues_live=" + queues.size();
        }

        /**
         * 排空全部 region 队列并退役所有桶。认领点统一结算
         * queued/pending/drained 计数；与并发提交的竞态由桶锁 +
         * retired + 提交者自撤三重兜底（见 enqueueAndPump）。
         */
        private java.util.List<Runnable> drainAllQueues() {
            final java.util.List<Runnable> drained = new java.util.ArrayList<>();
            for (final java.util.Map.Entry<Long, RegionQueue> entry : queues.entrySet()) {
                final RegionQueue queue = entry.getValue();
                synchronized (queue) {
                    Node node;
                    while ((node = queue.tasks.pollFirst()) != null) {
                        drained.add(node.task);
                    }
                    queue.inRotation = false;
                    queue.retired = true;
                }
                queues.remove(entry.getKey(), queue);
            }
            rotation.clear();
            if (!drained.isEmpty()) {
                queued.addAndGet(-drained.size());
                pending.addAndGet(-drained.size());
                drainedSettlements.add(drained.size());
            }
            return drained;
        }

        @Override
        public void shutdown() {
            // Mili fix(review2-8): shutdown 必须结算排队任务。旧实现只
            // pool.shutdown()，留在本执行器队列里的 slice 永不执行，
            // 调用方 latch 永久等待。现在把排队任务全部派给底层池
            // （池拒绝则锁外内联），再 shutdown 底层池等其跑完。
            // 排空认领点已结算 pending，结算派发不再计入 pending
            // （与旧版摘除队列后不计一致）。
            shutdown = true;
            final java.util.List<Runnable> queuedTasks = drainAllQueues();
            if (!queuedTasks.isEmpty()) {
                LOGGER.warn("[RegionTickPool] SLICE_POOL shutdown with {} queued slice(s); "
                        + "dispatching them for settlement", queuedTasks.size());
            }
            for (final Runnable task : queuedTasks) {
                try {
                    pool.execute(() -> {
                        try {
                            task.run();
                        } catch (Throwable t) {
                            LOGGER.error("[RegionTickPool] Slice worker task failed "
                                    + "during shutdown settlement", t);
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    runInline(task);
                }
            }
            pool.shutdown();
        }

        @Override
        public java.util.List<Runnable> shutdownNow() {
            shutdown = true;
            final java.util.List<Runnable> drained = drainAllQueues();
            for (final Runnable pooled : pool.shutdownNow()) {
                // pool 内排队 wrapper 永不运行：补结算其 pending/running，
                // 再把 wrapper 本身退回调用方（与旧版退回内容一致）。
                if (pooled instanceof PooledTask pooledTask) {
                    pooledTask.settleFromShutdownNow();
                }
                drained.add(pooled);
            }
            return drained;
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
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
     * Slice submission marked helpable (marker retained, help-any
     * disabled; see FairSliceExecutor.helpRunAnyQueued). Execution
     * is on slice workers or own-region help only.
     */
    public static void executeSliceHelpable(final long regionId,
                                            @NotNull final Runnable task) {
        ((FairSliceExecutor) SLICE_POOL).executeForRegion(regionId, task, true);
    }

    /**
     * Batch slice submission (helpable): one bucket lock, one
     * rotation offer, one coalesced pump for the whole batch.
     *
     * @return tasks rejected/retracted by shutdown that the
     *         caller must run inline; empty when all accepted.
     */
    public static java.util.List<Runnable> executeSliceBatchHelpable(
            final long regionId,
            @NotNull final java.util.List<Runnable> tasks) {
        return ((FairSliceExecutor) SLICE_POOL)
                .executeBatchForRegion(regionId, tasks, true);
    }

    /**
     * slice 队列在飞+排队数（控制器队列饱和判定输入）。
     * 在飞上限 = SLICE_WORKERS，超出部分即排队等待。
     * perf(lock-free): O(1) 原子读，不再持锁遍历全部 region 队列。
     */
    public static int sliceQueueDepth() {
        return ((FairSliceExecutor) SLICE_POOL).pendingCount();
    }

    /**
     * FairSliceExecutor 计数快照（提交/直派/轮转派发/help/内联/
     * 排空结算、pending 与 queued 峰值、槽位 CAS 重试、过期轮转
     * 条目等）。验证无锁化与计数对账用：静止态应满足
     * submissions = pool_completed + inline + help + drained
     * + shutdown_now_returned + pending。
     */
    public static String slicePoolStats() {
        return ((FairSliceExecutor) SLICE_POOL).statsSnapshot();
    }

    /**
     * perf round7: await that first help-runs this region's queued slice
     * tasks on the waiting tick thread.
     *
     * <p>Multi-region shape (spark XDSOIFqVCx, 100 regions): the 2 tick
     * threads are saturated while the 3 slice workers are ~92% parked,
     * because per-region spawn/entity work sat below the parallel
     * thresholds and ran serially on the tick threads. Lowering those
     * thresholds (spawn 512-&gt;96 chunks, entity 512-&gt;128) only helps
     * if the join cannot strand the tick thread behind the fair queue:
     * when every slice slot is busy, a region's worker tasks wait in
     * {@link FairSliceExecutor}'s per-region queue, the tick thread
     * pulls all ranges itself, and a plain latch await then waits for
     * queued tasks that have nothing left to pull. Help-running the
     * region's own queued tasks first (same mechanism as the chunk
     * slice help-run) settles those latch slots on the waiting thread;
     * tasks already running on workers are then awaited normally.
     * Safety: helped tasks are this region's own phase tasks, executed
     * with the same context-install/restore path as a rejected-submit
     * inline run; no other region's queue is touched, so fair rotation
     * shares are unchanged.</p>
     */
    public static void awaitWorkersHelpQueued(
            @NotNull final java.util.concurrent.CountDownLatch latch,
            @NotNull final String label,
            final long regionId) {
        while (latch.getCount() > 0L
                && ((FairSliceExecutor) SLICE_POOL).helpRunQueued(regionId)) {
            // Each helped task settles one latch slot (or pulls real
            // work); loop until none of this region's tasks are queued.
        }
        // Help-any is disabled (see helpRunAnyQueued): park in
        // awaitWorkers until own tasks settle on slice workers.
        awaitWorkers(latch, label, regionId);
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
        // Spin-then-park: the last worker is usually finishing
        // within microseconds of the join (own slice + help-queue
        // already drained); a short bounded spin avoids the
        // park/unpark signal round-trip in that case. Bounded
        // iterations only -- on a saturated quota a long spin
        // would steal the worker's core, so this stays in the
        // low tens of microseconds worst case.
        for (int spin = 0; spin < 256 && latch.getCount() > 0L; spin++) {
            Thread.onSpinWait();
        }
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
     * 该 region 的 chunk dispatch、原版随机刻兜底、entity 阶段与 spawn
     * 阶段（createState/collect/spawn 检查，见
     * {@link #stragglerFenceBlocks}）都跳过，不与未结束的 slice 并发写
     * 同一批 chunk/实体；最后一个 straggler 结束时由其回调自动摘除栅栏，
     * 下一 tick 恢复。同一 region 多代栅栏合并跟踪（Set），新栅栏不覆盖
     * 未结清的旧栅栏，任一代未清都挡住后续阶段。代价是该 region 在
     * straggler 结束前少 tick 若干轮 —— 安全优先，且有节流日志可观测。
     * region 注销时栅栏一并清理（见 unregister）。</p>
     */
    private static final ConcurrentHashMap<Long, java.util.Set<StragglerFence>>
            STRAGGLER_FENCES = new ConcurrentHashMap<>();

    static final class StragglerFence {
        final long regionId;
        final long generationId;
        final AtomicInteger remaining;
        /** Mili fix(review2-2): 失败结算的 slice 数（partial 判定）。 */
        final AtomicInteger failed = new AtomicInteger();
        /** Mili fix(review2-4): 全部 slice 结算时放行，供异常路径等待。 */
        private final java.util.concurrent.CountDownLatch settledLatch;
        private final java.util.concurrent.atomic.AtomicIntegerArray doneFlags;
        final long createdNanos = System.nanoTime();
        volatile long lastLogNanos;
        /** entity/spawn 阶段被栅栏挡下的节流日志时间戳（与 chunk 分开）。 */
        volatile long lastStageLogNanos;

        StragglerFence(final long regionId, final long generationId, final int sliceCount) {
            this.regionId = regionId;
            this.generationId = generationId;
            this.remaining = new AtomicInteger(Math.max(0, sliceCount));
            this.settledLatch = new java.util.concurrent.CountDownLatch(Math.max(0, sliceCount));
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
            if (doneFlags.compareAndSet(sliceIndex, 0, 1)) {
                settledLatch.countDown();
                if (remaining.decrementAndGet() == 0) {
                    // 合并跟踪：只摘除本代栅栏，同 region 其它未结清
                    // 代际继续挡住后续阶段；Set 空了才摘除 map 条目。
                    // compute 与 register 的 compute 按 key 原子互斥，
                    // 不会出现新栅栏加进已被摘除的 Set 而丢失跟踪。
                    STRAGGLER_FENCES.compute(regionId, (id, fences) -> {
                        if (fences == null) {
                            return null;
                        }
                        fences.remove(this);
                        return fences.isEmpty() ? null : fences;
                    });
                }
            }
        }

        /** slice 以失败结算（review2-2：partial，不结清随机刻 claim）。 */
        void sliceFailed(final int sliceIndex) {
            if (sliceIndex >= 0 && sliceIndex < doneFlags.length()
                    && doneFlags.get(sliceIndex) == 0) {
                failed.incrementAndGet();
            }
            sliceDone(sliceIndex);
        }

        /** 未提交 slice 的结算（提交循环异常时，review2-4）。 */
        void settleUnsubmitted(final boolean[] submitted) {
            for (int i = 0; i < submitted.length; i++) {
                if (!submitted[i]) {
                    sliceFailed(i);
                }
            }
        }

        /**
         * 等待全部 slice 真正结束（review2-4）：异常路径下后续阶段不得
         * 与 straggler 并发。超时只打日志继续等（同 awaitWorkers 口径）；
         * worker 真正卡死属 watchdog 领域，提前放行换并发写损坏更糟。
         */
        void awaitSettled(final String label) {
            for (int spin = 0; spin < 256 && settledLatch.getCount() > 0L; spin++) {
                Thread.onSpinWait();
            }
            boolean interrupted = false;
            final long startNanos = System.nanoTime();
            long lastLogNanos = startNanos;
            while (true) {
                try {
                    if (settledLatch.await(1L, TimeUnit.SECONDS)) {
                        break;
                    }
                    final long now = System.nanoTime();
                    if (now - lastLogNanos >= TimeUnit.SECONDS.toNanos(5L)) {
                        lastLogNanos = now;
                        LOGGER.warn("[RegionTickPool] Still waiting for {} straggler slice(s) "
                                        + "in region #{} gen={} ({} remaining, {}ms elapsed); "
                                        + "not proceeding to later tick stages",
                                label, regionId, generationId, remaining.get(),
                                TimeUnit.NANOSECONDS.toMillis(now - startNanos));
                    }
                } catch (InterruptedException e) {
                    interrupted = true;
                    LOGGER.warn("[RegionTickPool] Interrupted while waiting for {} "
                            + "straggler slices in region #{}; continuing to wait",
                            label, regionId);
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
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

    /**
     * 超时后登记栅栏；登记竞态下若 straggler 恰好全部结束，立即摘除。
     * 合并跟踪：新栅栏加入该 region 的栅栏 Set，绝不覆盖未结清的旧
     * 栅栏 —— 旧代 straggler 未结束前，后续阶段仍被挡住，哪怕新代
     * 先结清。
     */
    private static void registerStragglerFence(@NotNull final StragglerFence fence) {
        if (!fence.active()) {
            return;
        }
        STRAGGLER_FENCES.compute(fence.regionId, (id, fences) -> {
            final java.util.Set<StragglerFence> merged = fences != null
                    ? fences : ConcurrentHashMap.newKeySet();
            merged.add(fence);
            return merged;
        });
        if (!fence.active()) {
            // 登记竞态：sliceDone 的摘除可能跑在 add 之前，这里补摘；
            // 跑在 add 之后则由 sliceDone 自己摘除，两条路径都收敛。
            STRAGGLER_FENCES.compute(fence.regionId, (id, fences) -> {
                if (fences == null) {
                    return null;
                }
                fences.remove(fence);
                return fences.isEmpty() ? null : fences;
            });
            return;
        }
        LOGGER.warn("[RegionTickPool] Region #{} gen={} has {} straggler slice(s) after "
                        + "timeout ({} across all fenced generations); chunk/entity/spawn "
                        + "stages fenced until they finish",
                fence.regionId, fence.generationId, fence.remaining.get(),
                stragglerRemaining(fence.regionId));
    }

    /** 该 region 任一未结清栅栏（无则 null）；多代并存时取任意一代。 */
    private static StragglerFence activeStraggler(final long regionId) {
        final java.util.Set<StragglerFence> fences = STRAGGLER_FENCES.get(regionId);
        if (fences == null) {
            return null;
        }
        for (final StragglerFence fence : fences) {
            if (fence.active()) {
                return fence;
            }
        }
        return null;
    }

    /** 该 region 全部未结清栅栏的 straggler slice 总数（诊断日志）。 */
    private static int stragglerRemaining(final long regionId) {
        final java.util.Set<StragglerFence> fences = STRAGGLER_FENCES.get(regionId);
        if (fences == null) {
            return 0;
        }
        int total = 0;
        for (final StragglerFence fence : fences) {
            total += Math.max(0, fence.remaining.get());
        }
        return total;
    }

    /** 该 region 是否有未结束的 straggler slice（原版随机刻兜底也必须避让）。 */
    public static boolean hasActiveStraggler(final long regionId) {
        return activeStraggler(regionId) != null;
    }

    /**
     * entity/spawn 阶段入口的栅栏判定：chunk 阶段超时登记的栅栏同样
     * 挡住本 tick 后续的 entity 阶段与下一 tick 的 spawn 阶段
     * （ServerChunkCache.tickChunks 在 chunk dispatch 之前运行，只挡
     * chunk 时 spawn 的 createState/collect/spawn 检查与 entity tick
     * 都会与未结束 slice 并发写同一批 chunk/实体）。
     *
     * @return true 表示栅栏未清、调用方必须整段跳过该阶段
     */
    public static boolean stragglerFenceBlocks(final long regionId,
                                               @NotNull final String stage) {
        final StragglerFence fence = activeStraggler(regionId);
        if (fence == null) {
            return false;
        }
        final long now = System.nanoTime();
        if (now - fence.lastStageLogNanos >= TimeUnit.SECONDS.toNanos(5L)) {
            fence.lastStageLogNanos = now;
            LOGGER.warn("[RegionTickPool] Region #{} {} stage skipped: {} straggler "
                            + "slice(s) from gen={} still running ({}ms)",
                    regionId, stage, stragglerRemaining(regionId),
                    fence.generationId,
                    TimeUnit.NANOSECONDS.toMillis(now - fence.createdNanos));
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
    /** Mili fix(review2-2): 未结清（timeout/partial/not-run）累计计数。 */
    private static final java.util.concurrent.atomic.AtomicLong UNCOVERED_CLAIMS =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * Mili fix(review2-2): executor 内部 partial（预算截断/单 chunk 异常/
     * OOM 中断/SyncTask 未运行）按 region 记录最近一代 generation；
     * dispatch 结清 claim 前核对，命中则不结清，下一 tick 原版遍补跑。
     */
    private static final ConcurrentHashMap<Long, Long> PARTIAL_GENERATIONS =
            new ConcurrentHashMap<>();

    /** executor 报告本代 slice 只完成了部分随机刻（review2-2）。 */
    public static void markRandomTickPartial(final long regionId, final long generationId,
                                             final String reason, final int affectedChunks) {
        PARTIAL_GENERATIONS.put(regionId, generationId);
        LOGGER.warn("[RegionTickPool] Region #{} gen={} random ticks partial ({}: {} chunk(s)); "
                        + "claim left unsettled for vanilla fallback next tick",
                regionId, generationId, reason, affectedChunks);
    }

    static boolean consumePartialMark(final long regionId, final long generationId) {
        final Long marked = PARTIAL_GENERATIONS.get(regionId);
        if (marked != null && marked == generationId) {
            PARTIAL_GENERATIONS.remove(regionId, marked);
            return true;
        }
        return false;
    }

    /** 未结清 claim 累计数（诊断）。 */
    public static long uncoveredClaimCount() {
        return UNCOVERED_CLAIMS.get();
    }

    /**
     * 原版随机刻遍的门控判定（每 region 每 tick 调用一次，DAG dispatch 之前）。
     *
     * <p>26.3 门控落点在 ServerChunkCache.tickChunks：本方法返回 true
     * 才整遍跑 iterateTickingChunksFaster，slice 执行体不经逐 chunk
     * 门控，故不需要 26.2 的 VANILLA_PASS_ALLOWED / IN_SLICE_EXECUTION
     * 标记（那是 26.2 在 optimiseRandomTick 逐 chunk 门控的配套机制，
     * 勿移植到 26.3）。</p>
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
                                + "DAG chunk_tick last tick (uncovered total={}); "
                                + "running vanilla pass as fallback",
                        regionId, UNCOVERED_CLAIMS.get());
            }
            return true;
        }
        return false;
    }

    /**
     * DAG dispatch 真正完整执行后结清本 tick 的 claim（review2-2）。
     * timeout/partial/not-run 不得调用本方法 —— claim 留 PENDING，
     * 下一 tick {@link #claimRandomTickPass} 触发原版遍补跑。
     */
    static void markRandomTickCovered(final long regionId) {
        RANDOM_TICK_CLAIMS.put(regionId, CLAIM_COVERED);
    }

    // perf round4: per-thread section ownership memo for the vanilla
    // random-tick pass. isTickThreadFor per chunk cost ~7.7ms/tick on
    // the tick thread at 22k chunks (spark NXEg2DGK3c); ownership is a
    // property of the region section + current region for one tick, and
    // region merge/split happens between ticks, so memoising the last
    // section per thread keeps the full check semantics. Key includes
    // region id + world identity hash so a thread switching region or
    // world never reuses a stale verdict.
    // fix: 世代戳 —— memo 带 region tick 计数，tick 计数一变即失效。
    // 旧实现无世代戳：同一线程下一 tick 查同一 section/region 时直接
    // 命中上一 tick 的判定，region merge/split 或所有权转移后陈旧
    // verdict 会跨 tick 存活（误判拥有/不拥有）。现在跨 tick 必重查
    // isTickThreadFor，同 tick 内仍命中 memo。
    private static final ThreadLocal<long[]> OWNERSHIP_MEMO =
            ThreadLocal.withInitial(() -> new long[]{
                    Long.MIN_VALUE, Long.MIN_VALUE, 0L, Long.MIN_VALUE});

    public static boolean ownsChunkMemoised(
            final net.minecraft.server.level.ServerLevel level,
            final int chunkX, final int chunkZ) {
        final var region = io.papermc.paper.threadedregions.TickRegionScheduler
                .getCurrentRegion();
        if (region == null) {
            return ca.spottedleaf.moonrise.common.util.TickThread
                    .isTickThreadFor(level, chunkX, chunkZ);
        }
        // Mili start - fix(review): 分区键改用 Folia 实际的 region 尺寸
        // （gridExponent 默认 3 => 8 chunk；旧实现硬编码 >>5 隐含 32 chunk，
        // 会把相邻 2x2 个 region 折进同一键，同 tick 内跨区 chunk 共享 verdict）。
        final int sectionShift = io.papermc.paper.threadedregions.TickRegions.getRegionChunkShift();
        final long sectionKey = ((long) (chunkX >> sectionShift) << 32)
                | ((chunkZ >> sectionShift) & 0xffffffffL);
        // Mili end
        final long regionKey = region.getData().id * 31L
                + System.identityHashCode(level);
        final long tickStamp = region.getData().getCurrentTick();
        final long[] memo = OWNERSHIP_MEMO.get();
        if (memo[0] == sectionKey && memo[1] == regionKey
                && memo[3] == tickStamp) {
            return memo[2] != 0L;
        }
        final boolean owned = ca.spottedleaf.moonrise.common.util.TickThread
                .isTickThreadFor(level, chunkX, chunkZ);
        memo[0] = sectionKey;
        memo[1] = regionKey;
        memo[2] = owned ? 1L : 0L;
        memo[3] = tickStamp;
        return owned;
    }

    /** 本 tick 未完整覆盖：计数 + 节流日志，claim 不结清（review2-2）。 */
    static void markRandomTickUncovered(final long regionId, final String reason) {
        final long total = UNCOVERED_CLAIMS.incrementAndGet();
        final long now = System.nanoTime();
        final long last = LAST_UNCOVERED_LOG_NS.get();
        if (now - last >= TimeUnit.SECONDS.toNanos(5L)
                && LAST_UNCOVERED_LOG_NS.compareAndSet(last, now)) {
            LOGGER.warn("[RegionTickPool] Region #{} random ticks not fully covered ({}); "
                            + "claim left for vanilla fallback (uncovered total={})",
                    regionId, reason, total);
        }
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
     * Mili start - fix(P1): 超时后有界等待 straggler slice 终止的上限。
     * 150ms = 3 个名义 tick 周期（20 TPS），不是远小于一个 tick：这是
     * 超时后给 straggler 收尾的宽限窗口，窗口内结束则本轮直接结清；
     * 窗口后仍未结束则登记 straggler fence 挡住后续阶段（见下）。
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
        // Mili fix(review2-17): 配置值 clamp，防 0/负数/极端值导致除零或切片爆炸。
        this.parallelismThreshold = Math.max(1, Math.min(parallelismThreshold, 100_000));
        this.sliceSize = Math.max(1, Math.min(sliceSize, 100_000));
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

        // Mili start - 自适应 slice 并行度：活跃 region 观测打点
        // （统一调度内纯计算，见 AdaptiveSliceParallelism；开关
        // 关闭时不写入注册表，行为与原固定分区完全一致）。
        if (AdaptiveSliceParallelism.isEnabled()) {
            AdaptiveSliceParallelism.observeRegion(context.regionId);
        }
        // Mili end

        // Mili fix(review-4): straggler 栅栏未清时整轮跳过，不与上一代
        // 未结束的 slice 并发 tick 同一批 chunk。claim 同步结清，防止
        // 原版随机刻补跑重入（review-8）。
        final StragglerFence activeFence = activeStraggler(context.regionId);
        if (activeFence != null) {
            // Mili fix(review2-2): 栅栏跳过是 not-run，不结清 claim；
            // 下一 tick claimRandomTickPass 若栅栏仍在会结清防重入，
            // 若已清除则原版遍补跑这一遍。
            markRandomTickUncovered(context.regionId, "straggler fence");
            final long now = System.nanoTime();
            if (now - activeFence.lastLogNanos >= TimeUnit.SECONDS.toNanos(5L)) {
                activeFence.lastLogNanos = now;
                LOGGER.warn("[RegionTickPool] Region #{} chunk tick skipped: {} straggler "
                                + "slice(s) from gen={} still running ({}ms)",
                        context.regionId, stragglerRemaining(context.regionId),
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
        RegionizedWorldData capturedRegionData = null;
        // Mili fix(review2-13): 快照移入 try 降级。旧实现快照异常直接
        // 穿透 dispatch（调用方 tick 阶段被打断且无降级）；现在快照
        // 失败回退 ownedChunks，再失败则本轮不跑且不结清 claim，
        // 下一 tick 原版遍补跑。
        try {
            capturedRegionData = captureRegionData(context);
            if (capturedRegionData != null) {
                final var ticking = capturedRegionData.getEntityTickingChunks();
                final net.minecraft.world.level.chunk.LevelChunk[] raw = ticking.getRawDataUnchecked();
                final int size = ticking.size();
                chunkArray = new long[size];
                for (int i = 0; i < size; i++) {
                    chunkArray[i] = raw[i].getPos().pack();
                }
            }
        } catch (Throwable snapshotError) {
            LOGGER.error("[RegionTickPool] Chunk snapshot failed for region #{}; "
                    + "falling back to owned chunks", context.regionId, snapshotError);
            totalErrors.incrementAndGet();
            chunkArray = null;
        }
        if (chunkArray == null) {
            try {
                chunkArray = context.getOwnedChunks().toLongArray();
            } catch (Throwable ownedError) {
                LOGGER.error("[RegionTickPool] Owned-chunk fallback failed for region #{}; "
                        + "skipping chunk tick, claim left for vanilla fallback",
                        context.regionId, ownedError);
                totalErrors.incrementAndGet();
                markRandomTickUncovered(context.regionId, "snapshot failed");
                return;
            }
        }
        final long[] dispatchChunks = chunkArray;
        int chunkCount = dispatchChunks.length;
        if (chunkCount == 0) {
            markRandomTickCovered(context.regionId);
            return;
        }
        // Mili end

        long startNanos = System.nanoTime();
        // region 内 chunk 并行恒开，无模式开关；modeLabel 只区分执行后端。
        final String modeLabel = poolManager.isVirtualThreadMode() ? "virtual" : "platform";
        boolean tickTimedOut = false;
        // Mili start - fix: 零完成降级 —— 连续多轮零完成的 region 不再走并行切片，
        // 改为单 slice 串行，立即减少对全局 carrier 队列的压力。
        final boolean degraded = isDegraded(context.regionId);
        try {
            if (degraded || chunkCount < parallelismThreshold) {
                if (degraded && chunkCount >= parallelismThreshold) {
                    LOGGER.warn("[RegionTickPool] Region #{} degraded to single-slice "
                                    + "after consecutive zero-completion ticks", context.regionId);
                }
                tickTimedOut = !dispatchSingleSlice(context, dispatchChunks);
            } else if (poolManager.isVirtualThreadMode()) {
                tickTimedOut = !dispatchParallelVirtual(context, dispatchChunks, capturedRegionData);
            } else {
                tickTimedOut = !dispatchParallelPlatform(context, dispatchChunks, capturedRegionData);
            }
            // Mili fix(review2-2): 只有真正 completed 才结清 claim。
            // timeout/partial（slice 失败、executor 内部截断）/not-run
            // （tryBeginTick 失败）都不结清，下一 tick 原版遍补跑。
            // dispatch* 返回值语义即「完整完成」。
            if (!tickTimedOut) {
                markRandomTickCovered(context.regionId);
            } else {
                markRandomTickUncovered(context.regionId, "timeout/partial/not-run");
            }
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
            final int statsInterval = RegionTickPoolConfig.getStatsLogInterval();
            if (statsInterval > 0) {
                long total = diagnostics.getTotalTicksDispatched();
                if (total % statsInterval == 0L) {
                    LOGGER.info("[RegionTickPool] Stats: total_ticks={}, errors={}, timeouts={}, max_tick_ms={}, pending={}, slice_pool=[{}]",
                            total, diagnostics.getTotalErrors(), totalTimeouts.get(),
                            diagnostics.getMaxTickDurationMs(), getPendingChunkTickCount(),
                            slicePoolStats());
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
            // Mili fix(review2-2): not-run 不算 completed，claim 不结清。
            return false;
        }

        long generationId = gen.generationId();
        final StragglerFence fence = new StragglerFence(context.regionId, generationId, 1);
        boolean completed = true;
        boolean stageWired = false;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                // P0-2：非阻塞提交；返回 CompletionStage 表示 DAG 完成（成功/失败/取消）。
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                stageWired = true;
                // 连接完成阶段到 slice barrier —— arriveSlice/failSlice 由 DAG 完成回调驱动，
                // 而不是 region tick 线程同步调用。endTick 由调用方（外层 finally）执行。
                wireSliceCompletion(context, generationId, stage, fence, 0);
            } else {
                // Mili fix(review-8): 没有注册 executor 时旧实现只登记到达、
                // 随机刻整遍丢失。现在在 tick 线程串行兜底执行随机刻。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{}; "
                        + "running serial random-tick fallback", context.regionId);
                if (serialRandomTickFallback(context, chunkArray) > 0) {
                    fence.sliceFailed(0);
                } else {
                    fence.sliceDone(0);
                }
                context.arriveSlice(generationId);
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
            // Mili fix(review2-2): slice 失败/executor partial 不算 completed。
            if (completed && (fence.failed.get() > 0
                    || consumePartialMark(context.regionId, generationId))) {
                completed = false;
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            if (!stageWired) {
                fence.sliceFailed(0);
            }
            // Mili fix(review2-4): stage 可能仍在跑，等其结束再放行后续阶段
            // （已接线时由 wireSliceCompletion 结算栅栏，不提前结算）。
            fence.awaitSettled("single-slice");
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
    private boolean dispatchParallelVirtual(@NotNull final RegionTickContext context, final long[] chunkArray,
                                            final RegionizedWorldData capturedRegionData) {
        final long regionId = context.regionId;
        int total = chunkArray.length;

        // P1: 使用 Adaptive Slicer 动态计算 slice 大小
        int dynamicSliceSize = calculateDynamicSliceSize(regionId, total);
        // Mili start - perf: parallel slices sized to ~4 per worker (finer slices balance better; tick thread runs one small slice) (contiguous
        // ranges keep spatial locality; boundary cross-writes are the same class
        // Folia accepts between regions). Serial sizing (16) would drown in
        // submission overhead.
        int actualSliceSize = Math.max(1, Math.min(sliceSize, dynamicSliceSize));
        actualSliceSize = Math.max(actualSliceSize,
                (total + SLICE_PARALLELISM * 4 - 1) / (SLICE_PARALLELISM * 4));
        int sliceCount = Math.max(1, (total + actualSliceSize - 1) / actualSliceSize);
        // Mili end

        // Mili start - 自适应 slice 并行度：原固定分区数作上限与
        // fallback，控制器按活跃 region 数、slice 队列深度
        // （含实体/spawn slice 的在飞+排队）与本 region chunk 数
        // 收敛本 tick 分区数（多 region 少切减争抢/join，单 region
        // 放开到原上限）。决策在 DAG chunk_tick 节点提交前、统一
        // 调度内纯计算，不起线程；结果恒在 [2, 原分区数] 内
        // （原分区数 1 时不变），同一批 chunk 仍连续无重叠无遗漏
        // 切分并全部 tick，join/fence/claim 语义不变。开关关闭
        // 时 decideSliceCap 原样返回原分区数，行为完全一致。
        if (AdaptiveSliceParallelism.isEnabled()) {
            final int sliceCap = AdaptiveSliceParallelism.decideSliceCap(
                    sliceCount, SLICE_WORKERS,
                    ((FairSliceExecutor) SLICE_POOL).pendingCount(), total);
            if (sliceCap < sliceCount) {
                actualSliceSize = (total + sliceCap - 1) / sliceCap;
                // 按新 slice 尺寸重算实际分区数（≤ sliceCap），
                // 避免末 slice 为空（如 total=10、cap=6、尺寸 2
                // 时实际只有 5 个非空 slice）。
                sliceCount = Math.max(1, (total + actualSliceSize - 1) / actualSliceSize);
            }
        }
        // Mili end

        long deadline = System.nanoTime() + TICK_INTERVAL_NANOS;
        TickGeneration gen = context.tryBeginTick(sliceCount, deadline);
        if (gen == null) {
            LOGGER.debug("[RegionTickPool] Region #{} virtual tick skipped — already ticking", regionId);
            return false; // review2-2: not-run

        }

        final long generationId = gen.generationId();

        // RegionizedWorldData 由 dispatch 快照时捕获一次传入
        // （旧实现在此重复捕获）；快照走 ownedChunks 回退时为 null，
        // 此时补捕获一次。
        final RegionizedWorldData regionData = capturedRegionData != null
                ? capturedRegionData : captureRegionData(context);
        if (regionData == null) {
            LOGGER.warn("[RegionTickPool] No region data for virtual dispatch in region #{} — falling back to single-slice",
                    regionId);
            boolean fallbackCompleted = fallbackSingleSlice(context, chunkArray, generationId, sliceCount);
            return fallbackCompleted;
        }

        // Mili fix: 无当前 region 上下文时不得并行派发（worker 会安装
        // 空 region、slice 0 也不在 region tick 线程上）；降级单 slice，
        // 其 executor/串行兜底自带 ownership 判定，claim 语义不变。
        if (io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegion() == null) {
            LOGGER.warn("[RegionTickPool] No current region for parallel dispatch in region #{}"
                            + " — falling back to single-slice", regionId);
            return fallbackSingleSlice(context, chunkArray, generationId, sliceCount);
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
        final boolean[] submitted = new boolean[sliceCount];
        try {
            // 提交所有 slice 任务
            // Mili perf(tail): pull-range 分工替代固定分区。提交的
            // task 数/latch/fence/公平份额不变（仍 sliceCount 个），
            // 但每个 executor 从共享 cursor 认领约 1/(2*sliceCount)
            // 的 range 直到认领完：worker 在公平队列排队或被抢占时，
            // tick 线程与其余 worker 直接认领它原固定份额的 range，
            // join 尾巴由「一整个 slice」收敛到「一个 range」。
            // cursor 原子认领保证每 range 恰好一个执行者，覆盖与
            // 固定分区完全一致；共享同一 chunkArray，省掉每 slice
            // copyOfRange。range 粒度 2/slice（旧 4/slice）：认领
            // 原子操作与 range 边界信号减半，join 尾巴仍由一个
            // range 界定且 help-queued 可整段接管；range 下限 16
            // chunk 防认领过密，上限为名义 slice 尺寸
            // （sliceCount=1 时退化为整段）。
            final java.util.concurrent.atomic.AtomicInteger pullCursor =
                    new java.util.concurrent.atomic.AtomicInteger();
            final int pullRangeSize = Math.max(1, Math.min(actualSliceSize,
                    Math.max(16, (total + sliceCount * 2 - 1) / (sliceCount * 2))));
            RegionTickSlice firstSlice = null;
            int firstChunks = 0;
            // Worker slices are collected and submitted as one
            // batch after the loop (one bucket lock / rotation
            // offer / coalesced pump; see executeSliceBatchHelpable).
            final java.util.List<Runnable> batchTasks = new java.util.ArrayList<>();
            // Tick-thread pull quota (slice 0 only, adaptive
            // controller on): claim at most an equal executor
            // share of the ranges (aligned to a range boundary),
            // leaving the
            // rest for the slice tasks even if they start late in
            // the fair queue. Without it the tick thread pulled
            // every range while its slice task queued, the task
            // then found the cursor exhausted, and slice workers
            // starved between phase bursts (2026-12-31 spark, 50
            // regions tick4+slice2: slice waiting 36%, tick
            // waiting 35%; 100 regions slice waiting 9%). Worker
            // slices stay unrestricted -- including one help-run
            // on this tick thread in the join below, which is how
            // the quota share is settled if no worker started.
            // Controller off keeps the unrestricted legacy pull.
            final int tickPullLimit = AdaptiveSliceParallelism.isEnabled()
                    && sliceCount > 1
                    ? Math.min(total, (((total + sliceCount - 1) / sliceCount
                            + pullRangeSize - 1) / pullRangeSize) * pullRangeSize)
                    : Integer.MAX_VALUE;
            for (int i = 0; i < sliceCount; i++) {
                RegionTickSlice slice = RegionTickSlice.pullSlice(
                        context, chunkArray, i, generationId, pullCursor, pullRangeSize,
                        i == 0 ? tickPullLimit : Integer.MAX_VALUE);
                final int sliceIndex = i;
                final int chunksInSlice = actualSliceSize;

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
                    // context.region 构造期非空且即本 dispatch 的 region；
                    // 不取 getCurrentRegion()（提交线程上下文变化时可为
                    // null 或别的 region，worker 会装错上下文）。
                    final var region = context.region;
                    final Thread submitter = Thread.currentThread();
                    final Runnable sliceTask = () -> {
                        final Thread cur = Thread.currentThread();
                        // 内联兜底（提交被拒）在 tick 线程执行时不得覆盖/清除
                        // tick 线程自身的 region 上下文。
                        final boolean installContext = cur != submitter;
                        // Mili fix(review2-7): save/restore 而非无条件 clear，
                        // 嵌套 slice 时不抹掉外层上下文。
                        final var prevRegion = installContext
                                && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w0
                                ? w0.currentTickingRegion : null;
                        final var prevData = installContext
                                && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread w1
                                ? w1.currentTickingWorldRegionizedData : null;
                        try {
                            // 安装也在 try 内：安装抛错进 catch 结算栅栏，
                            // 不让该 slice 的 fence 计数永不归零（region
                            // 被永久栅栏）。finally 恢复外层上下文。
                            if (installContext
                                    && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                worker.currentTickingRegion = region;
                                worker.currentTickingWorldRegionizedData = regionData;
                                // DAG ownership: tick thread delegates this generation's
                                // slice to the worker; join before tick proceeds.
                                worker.setRegionOwnership(regionId, generationId);
                            }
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
                                fence.sliceFailed(sliceIndex);
                            }
                        } finally {
                            if (installContext
                                    && cur instanceof fun.bm.mili.lmili.thread.scheduler.MiliTickThread worker) {
                                // ownership 同样 save/restore：嵌套 slice
                                // 不得抹掉外层 ownership（prevRegion 为
                                // 外层 region；无外层才 clear）。generation
                                // 取外层 region 当前 tick（ownsRegion 只
                                // 校验非 0 与 regionId，见 MiliTickThread；
                                // 该类无 ownership getter，无法原样恢复
                                // 外层 token generation）。
                                if (prevRegion != null) {
                                    worker.setRegionOwnership(prevRegion.id,
                                            Math.max(1L, prevRegion.getData().getCurrentTick()));
                                } else {
                                    worker.clearRegionOwnership();
                                }
                                worker.currentTickingRegion = prevRegion;
                                worker.currentTickingWorldRegionizedData = prevData;
                            }
                        }
                    };
                    submitted[sliceIndex] = true;
                    batchTasks.add(sliceTask);
                }
                // Mili end
            }

            if (!batchTasks.isEmpty()) {
                // Rejected/retracted tasks run inline on the tick
                // thread (ownership is already here), same
                // settlement as the old per-task rejected path:
                // no latch/fence slot is left waiting.
                for (final Runnable rejectedTask
                        : executeSliceBatchHelpable(regionId, batchTasks)) {
                    LOGGER.error("[RegionTickPool] Slice submission rejected for region #{}; "
                            + "running inline", regionId);
                    rejectedTask.run();
                }
            }

            if (firstSlice != null) {
                submitted[0] = true;
                try {
                    executeSliceOnCurrentThread(regionData, firstSlice, 0, firstChunks,
                            regionId, context, generationId, fence);
                } catch (Throwable t) {
                    LOGGER.error("[RegionTickPool] Slice #0 failed for region #{}", regionId, t);
                    totalErrors.incrementAndGet();
                    if (!fence.isSettled(0)) {
                        fence.sliceFailed(0);
                    }
                }
            }

            // Mili perf(load-balance): slice 0 跑完后 tick 线程不再
            // 直接进 awaitTickCompletion 干等 —— 帮跑本 region 仍在
            // FairSliceExecutor 队列里排队的 slice，直到队列空或本代
            // slice 全部结算（fence 不再 active）。固定 slice 0 份额
            // 跑完就等是屏障浪费的主要来源（spark：tick 线程约四成
            // 时间在等待）。安全性：被帮跑的 slice task 自带
            // installContext = cur != submitter 判断，在 tick 线程
            // （即 submitter）执行时不覆盖自身 region 上下文，
            // ownership 本就在 tick 线程 —— 与上方「提交被拒内联
            // 执行」是同一条已验证路径。fence/claim/超时语义不变：
            // 帮跑的 slice 照常经 wireSliceCompletion 结算 fence，
            // awaitTickCompletion 的 deadline 不变，帮跑只是把等待
            // 时间换成执行时间。
            while (fence.active()
                    && ((FairSliceExecutor) SLICE_POOL).helpRunQueued(regionId)) {
                // 帮跑了一个排队 slice；队列空或全部结算后退出进等待
            }
            // Help-any disabled: park in awaitTickCompletion.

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
            if (completed && (fence.failed.get() > 0
                    || consumePartialMark(regionId, generationId))) {
                // perf round4: was silent; an unsettled claim makes the
                // vanilla pass re-run random ticks next tick (double
                // pass), so the reason must be visible in the log.
                LOGGER.warn("[RegionTickPool] Region #{} gen={} chunk tick "
                                + "partial (failedSlices={}); claim left for "
                                + "vanilla fallback",
                        regionId, generationId, fence.failed.get());
                completed = false; // review2-2: partial 不结清 claim
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Virtual dispatch failed for region #{}", regionId, throwable);
            totalErrors.incrementAndGet();
            // Mili fix(review2-4): catch 后不得让后续 tick 阶段与
            // straggler 并发。未提交 slice 先结算（防等不到），已提交
            // 的等其真正结束才返回；栅栏同时登记挡住下一 tick 重入。
            fence.settleUnsubmitted(submitted);
            registerStragglerFence(fence);
            fence.awaitSettled("virtual");
            completed = false;
        } finally {
            asyncCatcherManager.release();
            context.endTick();
        }
        return completed;
    }

    // Mili start - fix(P1): straggler fence —— 有界等待被中断的 slice 真正终止。
    // cancel(true) 只是中断请求；这里最多再等 STRAGGLER_FENCE_NS（150ms，
    // 即 3 个名义 tick 周期的收尾宽限），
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
     * Platform 模式 —— 与 virtual 模式共用同一真并行执行体。
     *
     * <p>旧实现硬编码 {@code inlineSlices = Boolean.TRUE} 在 tick 线程串行
     * 执行各 slice（UnifiedRuntime / 贪心 worker 分支不可达），且先以
     * generationId=0 构造一遍 slices 再丢弃重建（双倍构造）。现在直接
     * 走 {@link #dispatchParallelVirtual} 的 SLICE_POOL 并行路径：worker
     * 安装 region ownership、tick 线程跑 slice 0、join 后才返回、
     * straggler fence 与随机刻 claim 语义完全一致。use-virtual-threads
     * 只影响 WorkerPoolManager 的旧 worker 池，不再决定 chunk slice
     * 是否并行。</p>
     */
    private boolean dispatchParallelPlatform(@NotNull final RegionTickContext context, final long[] chunkArray,
                                             final RegionizedWorldData capturedRegionData) {
        return dispatchParallelVirtual(context, chunkArray, capturedRegionData);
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
        wireSliceCompletion(context, generationId, stage, fence, sliceIndex, 1);
    }

    /**
     * @param arrivals 本 stage 完成时要补齐的 arrive 次数（review2-1）：
     *                 fallbackSingleSlice 以 1 个 slice 顶替 tryBeginTick
     *                 登记的 N 个 slice 时，stage 真正结束才补齐 N 次，
     *                 既不空等超时、也不提前放行。
     */
    private static void wireSliceCompletion(RegionTickContext context, long generationId,
                                            java.util.concurrent.CompletionStage<Void> stage,
                                            StragglerFence fence, int sliceIndex,
                                            int arrivals) {
        stage.whenComplete((result, error) -> {
            try {
                if (error != null) {
                    context.failSlice(generationId, error);
                    for (int i = 1; i < arrivals; i++) {
                        context.arriveSlice(generationId);
                    }
                } else {
                    for (int i = 0; i < arrivals; i++) {
                        context.arriveSlice(generationId);
                    }
                }
            } finally {
                // Mili fix(review-4): DAG stage 真正结束才结算栅栏计数。
                if (fence != null) {
                    if (error != null) {
                        fence.sliceFailed(sliceIndex);
                    } else {
                        fence.sliceDone(sliceIndex);
                    }
                    // fallback 顶替的其余 slice 随本 stage 一并结算。
                    for (int i = 1; i < arrivals; i++) {
                        if (error != null) {
                            fence.sliceFailed(i);
                        } else {
                            fence.sliceDone(i);
                        }
                    }
                }
            }
        });
    }

    /**
     * 捕获当前 region 的 RegionizedWorldData。
     */
    private RegionizedWorldData captureRegionData(@NotNull final RegionTickContext context) {
        try {
            // Mili fix(review2-13): 从 context.region 本身取其
            // RegionizedWorldData。旧实现 world.getCurrentWorldData()
            // 取的是调用线程当前 region 的数据 —— 调用线程不在本
            // region（嵌套/跨 region 调用）时会拿到别的 region 的数据。
            final ServerLevel world = context.region.getData().world;
            if (world != null) {
                return context.region.getData()
                        .getOrCreateRegionizedDataPublic(world.worldRegionData);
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
    private boolean fallbackSingleSlice(@NotNull final RegionTickContext context,
                                        final long[] chunkArray, final long generationId,
                                        final int expectedSlices) {
        // Mili fix(review2-1): 调用方已以 tryBeginTick(sliceCount) 登记
        // N 个 slice，旧 fallback 只 arrive 1 次，awaitTickCompletion
        // 空等满 4s 超时。现在以 expectedSlices 补齐 arrive（stage
        // 真正结束时由 wireSliceCompletion 一并结算），不空等、
        // 不提前放行。
        final int expected = Math.max(1, expectedSlices);
        final StragglerFence fence = new StragglerFence(context.regionId, generationId, expected);
        boolean completed = true;
        boolean stageWired = false;
        try {
            RegionTickExecutor executor = RegionTickExecutor.getRegisteredExecutor();
            if (executor != null) {
                RegionTickSlice slice = new RegionTickSlice(context, chunkArray, 0, generationId);
                CompletionStage<Void> stage = executor.executeSliceStage(null, slice, context);
                stageWired = true;
                wireSliceCompletion(context, generationId, stage, fence, 0, expected);
            } else {
                // Mili fix(review-5/8): 无 executor 时旧实现不 arrive，
                // awaitTickCompletion 空等满超时且随机刻丢失；改为串行兜底。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{}; "
                        + "running serial random-tick fallback", context.regionId);
                final boolean partial = serialRandomTickFallback(context, chunkArray) > 0;
                for (int i = 0; i < expected; i++) {
                    context.arriveSlice(generationId);
                    if (partial) {
                        fence.sliceFailed(i);
                    } else {
                        fence.sliceDone(i);
                    }
                }
            }
            completed = context.awaitTickCompletion();
            if (!completed) {
                totalTimeouts.incrementAndGet();
                context.checkTimeout();
                registerStragglerFence(fence);
            }
            if (completed && (fence.failed.get() > 0
                    || consumePartialMark(context.regionId, generationId))) {
                completed = false; // review2-2: partial 不结清 claim
            }
        } catch (Throwable throwable) {
            LOGGER.error("[RegionTickPool] Fallback single-slice tick failed for region #{}", context.regionId, throwable);
            context.failSlice(generationId, throwable);
            for (int i = 1; i < expected; i++) {
                context.arriveSlice(generationId);
            }
            if (!stageWired) {
                for (int i = 0; i < expected; i++) {
                    fence.sliceFailed(i);
                }
            }
            fence.awaitSettled("fallback"); // review2-4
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
    /** @return 失败/未执行的 chunk 数（&gt;0 即 partial，review2-2） */
    private int serialRandomTickFallback(@NotNull final RegionTickContext context,
                                          final long[] chunkArray) {
        return serialRandomTickFallback(context, chunkArray, 0, chunkArray.length);
    }

    /**
     * Slice 版串行兜底：pull slice 从共享 cursor 认领 range 执行
     * （与 executor 路径同一分工，覆盖不重不漏）；固定 slice 只跑
     * 自身 segment，绝不整表重跑共享 backing array。
     */
    private int serialRandomTickFallback(@NotNull final RegionTickContext context,
                                          @NotNull final RegionTickSlice slice) {
        if (!slice.isPullSlice()) {
            return serialRandomTickFallback(context, slice.chunkPositions,
                    slice.chunkOffset, slice.chunkOffset + slice.chunkLength);
        }
        int failures = 0;
        int executed = 0;
        int from;
        while ((from = slice.claimPullRange()) >= 0) {
            final int to = Math.min(from + slice.pullRangeSize(), slice.chunkLength);
            final int rangeFailures =
                    serialRandomTickFallback(context, slice.chunkPositions, from, to);
            failures += rangeFailures;
            executed += (to - from) - rangeFailures;
            // OOM 只中断当前 range（内层），其余 executor 照常认领，
            // 与 executor 路径的 OOM 语义一致；partial 由 failures>0 判定。
        }
        slice.setExecutedChunks(executed);
        return failures;
    }

    private int serialRandomTickFallback(@NotNull final RegionTickContext context,
                                          final long[] chunkArray,
                                          final int from, final int to) {
        final ServerLevel level;
        try {
            level = context.region.getData().world;
        } catch (Throwable t) {
            LOGGER.error("[RegionTickPool] Serial random-tick fallback has no level for region #{}",
                    context.regionId, t);
            return to - from;
        }
        if (level == null) {
            return to - from;
        }
        int failures = 0;
        final int randomTickSpeed = Math.max(0,
                level.getGameRules().get(net.minecraft.world.level.gamerules.GameRules.RANDOM_TICK_SPEED));
        // 26.3 无 slice 执行标记：原版遍门控在 tickChunks 整遍层，
        // 本兜底逐 chunk 经 isTickThreadFor 判定，不会被门控跳过。
        for (int idx = from; idx < to; idx++) {
            final long chunkPosLong = chunkArray[idx];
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
            } catch (OutOfMemoryError oom) {
                // Mili fix(review2-18): OOM 中断整批，不再逐 chunk 继续
                // 分配放大内存压力；剩余 chunk 记 partial 下 tick 补跑。
                LOGGER.error("[RegionTickPool] OOM in serial fallback at [{}, {}] "
                        + "in region #{}; interrupting fallback", chunkX, chunkZ,
                        context.regionId, oom);
                totalErrors.incrementAndGet();
                return failures + 1;
            } catch (Throwable t) {
                LOGGER.error("[RegionTickPool] Serial fallback tickChunk failed at [{}, {}] "
                        + "in region #{}", chunkX, chunkZ, context.regionId, t);
                totalErrors.incrementAndGet();
                failures++;
            }
        }
        return failures;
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
        // Mili fix(review2-7): save/restore，不无条件 clear 外层上下文。
        final RegionizedWorldData prevRegionData = RegionDataThreadLocal.getCurrent();
        long sliceStartNanos = System.nanoTime();
        CompletionStage<Void> sliceStage = null;
        // 修复：failSlice 已 markTaskCompleted + countDown，finally 再 arriveSlice
        // 会让本 generation 被登记两次 → completedTasks 提前达到 expectedTasks，
        // barrier 在本轮仍有 slice 执行时就放行，下一 tick 与上一轮并发写 chunk。
        boolean arrived = false;
        try {
            // 安装也在 try 内：setCurrent 抛错进 catch failSlice，
            // finally 结算栅栏，不让 latch/fence 永不归零。
            RegionDataThreadLocal.setCurrent(regionData);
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
            RegionDataThreadLocal.setCurrent(prevRegionData);
            // P1: 记录 slice 执行时间用于 Adaptive Slicing
            long sliceElapsedNanos = System.nanoTime() - sliceStartNanos;
            // Pull mode: learn from the actually-pulled share. An
            // executor that claimed no range (tick thread pulled
            // everything first) reports 0 and must not teach the
            // slicer that a nominal slice is nearly free.
            final int executedChunks = slice.getExecutedChunks();
            if (executedChunks > 0 || !slice.isPullSlice()) {
                recordSliceExecution(regionId,
                        executedChunks > 0 ? executedChunks : chunksInSlice, sliceElapsedNanos);
            }
            // P0-2：arriveSlice 由 DAG 完成回调（wireSliceCompletion）驱动，
            // 保证在 DAG 真正完成时才发生（generation 隔离）。
            if (arrived) {
                // 已在 catch 中通过 failSlice 结算，禁止重复登记
                if (fence != null) {
                    fence.sliceFailed(sliceIndex);
                }
            } else if (sliceStage != null) {
                wireSliceCompletion(context, generationId, sliceStage, fence, sliceIndex);
            } else {
                // Mili fix(review-8): 没有执行器可用 → 串行兜底随机刻后登记到达，
                // 不再整 slice 静默丢失。
                LOGGER.warn("[RegionTickPool] No RegionTickExecutor registered for region #{} "
                        + "slice #{}; running serial random-tick fallback", regionId, sliceIndex);
                final boolean partial = serialRandomTickFallback(context, slice) > 0;
                context.arriveSlice(generationId);
                if (fence != null) {
                    if (partial) {
                        fence.sliceFailed(sliceIndex);
                    } else {
                        fence.sliceDone(sliceIndex);
                    }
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
        PARTIAL_GENERATIONS.remove(regionId);
        // R4-修复: 清理 Adaptive Slicer 统计（region 已销毁，无需保留其 slice 历史）
        regionSlicers.remove(regionId);
        // Mili start - fix: 清理零完成熔断器状态
        zeroCompleteTrackers.remove(regionId);
        // Mili start - 自适应 slice 并行度：摘除活跃 region 观测
        // 记录（开关关闭时注册表为空，remove 无副作用）。
        AdaptiveSliceParallelism.forgetRegion(regionId);
        // Mili end
    }

    /**
     * 获取 pending chunk tick 数量。
     */
    public int getPendingChunkTickCount() {
        int fencedGenerations = 0;
        for (final java.util.Set<StragglerFence> fences : STRAGGLER_FENCES.values()) {
            fencedGenerations += fences.size();
        }
        return ((FairSliceExecutor) SLICE_POOL).pendingCount() + fencedGenerations;
    }

    /**
     * 获取总超时次数。
     */
    public int getTotalTimeouts() {
        return totalTimeouts.get();
    }

    /** 累计 dispatch/slice 错误次数（/miperf 指标）。 */
    public int getTotalErrors() {
        return totalErrors.get();
    }

    /** 当前被 straggler fence 挡住的 region 数（/miperf 指标）。 */
    public static int activeStragglerRegionCount() {
        int count = 0;
        for (final java.util.Set<StragglerFence> fences : STRAGGLER_FENCES.values()) {
            for (final StragglerFence fence : fences) {
                if (fence.active()) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    // ---- P1: Adaptive Slicing 支持 ----

    /**
     * 获取指定 Region 的 AdaptiveSlicer。
     */
    public AdaptiveSlicer.RegionAdaptiveSlicer getRegionSlicer(long regionId) {
        // get-first: computeIfAbsent takes the bin lock + lambda on
        // every call; the steady-state hit is a plain CHM get.
        AdaptiveSlicer.RegionAdaptiveSlicer slicer = regionSlicers.get(regionId);
        if (slicer == null) {
            slicer = regionSlicers.computeIfAbsent(regionId,
                    id -> new AdaptiveSlicer.RegionAdaptiveSlicer(id, 0.1));
        }
        return slicer;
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
        ZeroCompleteTracker tracker = zeroCompleteTrackers.get(regionId);
        if (tracker == null) {
            tracker = zeroCompleteTrackers.computeIfAbsent(regionId,
                    id -> new ZeroCompleteTracker());
        }
        tracker.record(zeroComplete);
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
