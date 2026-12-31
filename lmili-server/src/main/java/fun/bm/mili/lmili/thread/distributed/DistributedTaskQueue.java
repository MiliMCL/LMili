package fun.bm.mili.lmili.thread.distributed;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 分布式任务队列 —— 三层分布式协调调度的 B 层
 * （见 DISTRIBUTED-SCHEDULING.md §3）。
 *
 * <p>多个工作线程（既有 region tick 线程与 slice worker，
 * 本类不创建任何线程）共享一个有界任务池，动态领取任务：</p>
 * <ul>
 *   <li><b>任务归属</b>：每条任务带 home 自治调度器 id、
 *       regionId（{@code -1} = 无绑定任务，任意 worker 可领）
 *       与分配 epoch。region 绑定任务只能被该 region 的
 *       tick 载体领取（领取方以 region 过滤声明自己能跑
 *       哪些 region），保证世界状态只在目标 region 的
 *       tick 上下文被触碰。</li>
 *   <li><b>所有权/epoch 校验</b>（§14.4）：region 迁移
 *       （C 层再平衡）时分配 epoch 递增；队列中旧 epoch
 *       的任务被领取时由领取方校验并以新 epoch 重入队
 *       （不丢、不重复执行）。每次领取发唯一所有权令牌
 *       （单调递增），execute/abort/requeue 必须令牌与
 *       任务当前所有者一致——旧凭证（重入队后被他人
 *       重新领取、已结清后复用）一律拒绝并计数，
 *       body 恰好执行一次。</li>
 *   <li><b>背压</b>：池有界，满时 offer 返回
 *       {@link OfferResult#BACKPRESSURE}，提交方显式处理，
 *       不无界堆积、不静默丢弃。</li>
 *   <li><b>优先级 + 公平性下限</b>：HIGH/NORMAL/LOW 三级；
 *       等待超过 aging 阈值的任务有效优先级提升一级
 *       （防低优先级饿死）；同有效优先级下按 home 调度器
 *       已服务计数轮转（防单个调度器的任务洪泛挤占全池）。</li>
 *   <li><b>窃取</b>：worker 先领自己 home 调度器的任务；
 *       自己无任务（或对端积压达到窃取阈值）时可领对端
 *       的无绑定任务 —— A 层负载交换决定是否开启窃取，
 *       本类只执行领取语义。</li>
 * </ul>
 *
 * <p>实现：单锁保护的任务表 + 领取时线性扫描选优。
 * 任务池的典型深度是「每 region 本地任务 + 无绑定任务」，
 * 远小于 slice 分区量级；扫描换取的是选择语义的确定性
 * （优先级/aging/公平/窃取一处判定），且领取发生在
 * tick 边界而非 slice 热路径。若深度长期破万，应换
 * 分桶堆并保持同一选择语义（见文档迁移步骤）。</p>
 */
public final class DistributedTaskQueue {

    /** 任务优先级（数值小者先领取，同级 FIFO）。 */
    public enum Priority {
        HIGH(0),
        NORMAL(1),
        LOW(2);

        final int rank;

        Priority(final int rank) {
            this.rank = rank;
        }
    }

    /** offer 结果：提交方据此决定保留/拒绝，永不静默丢弃。 */
    public enum OfferResult {
        ACCEPTED,
        /** 池满：背压，提交方保留或显式拒绝并计数。 */
        BACKPRESSURE,
        /** 队列已关闭。 */
        REJECTED
    }

    /** 任务状态（单向推进，恰好一次结清）。 */
    public enum State {
        QUEUED,
        CLAIMED,
        DONE,
        FAILED,
        ABORTED
    }

    /** 无绑定任务的 regionId（任意 worker 可领取）。 */
    public static final long UNBOUND_REGION = -1L;

    /** aging 阈值：等待超过此纳秒数的任务有效优先级提升一级。 */
    static final long AGING_NANOS = 50_000_000L; // 50ms

    /** 队列中的一条任务。body 只在领取校验通过后执行一次。 */
    public static final class Task {
        public final long id;
        public final int homeSchedulerId;
        public final long regionId;
        public final Priority priority;
        /** 截止时刻（nanoTime）；0 = 无截止时间。 */
        public final long deadlineNanos;
        final long seq;
        final long enqueuedNanos;
        private final Runnable body;

        private volatile State state = State.QUEUED;
        private volatile long assignmentEpoch;
        private volatile String claimedBy;
        private volatile int requeues;
        /** 当前所有权令牌（§14.4）：每次领取换新，0 = 无所有者。 */
        private volatile long ownerToken;

        private Task(final long id, final int homeSchedulerId, final long regionId,
                     final long assignmentEpoch, final Priority priority,
                     final long deadlineNanos,
                     final long seq, final Runnable body) {
            this.id = id;
            this.homeSchedulerId = homeSchedulerId;
            this.regionId = regionId;
            this.assignmentEpoch = assignmentEpoch;
            this.priority = priority;
            this.deadlineNanos = deadlineNanos;
            this.seq = seq;
            this.enqueuedNanos = System.nanoTime();
            this.body = body;
        }

        public State state() {
            return state;
        }

        public long assignmentEpoch() {
            return assignmentEpoch;
        }

        public String claimedBy() {
            return claimedBy;
        }

        public int requeues() {
            return requeues;
        }

        public boolean isUnbound() {
            return regionId == UNBOUND_REGION;
        }

        public boolean hasDeadline() {
            return deadlineNanos != 0L;
        }

        /** 当前所有权令牌（0 = 无所有者/已结清）。 */
        public long ownerToken() {
            return ownerToken;
        }
    }

    /**
     * 一次成功领取的凭证。领取方先做 epoch/所有权校验，
     * 通过后 {@link #execute()}，不通过则
     * {@link DistributedTaskQueue#requeue(Claim, long)} 以
     * 新 epoch 重入队。凭证不可复用：execute/abort 后
     * 再次调用返回 false。
     */
    public static final class Claim {
        private final DistributedTaskQueue queue;
        public final Task task;
        /** 本次领取的所有权令牌（与任务当前令牌比对）。 */
        public final long ownerToken;
        private boolean settled;

        private Claim(final DistributedTaskQueue queue, final Task task,
                      final long ownerToken) {
            this.queue = queue;
            this.task = task;
            this.ownerToken = ownerToken;
        }

        /** 令牌校验（调用方须持 queue.lock）：仍是当前所有者。 */
        private boolean ownsTaskLocked() {
            return !settled && task.state == State.CLAIMED
                    && task.ownerToken == ownerToken;
        }

        /**
         * 执行任务 body（恰好一次）。body 抛异常时状态转
         * FAILED 并向上抛，领取方计数后继续下一条。
         *
         * @return true = 本次执行了 body
         */
        public boolean execute() {
            synchronized (queue.lock) {
                if (!ownsTaskLocked()) {
                    queue.duplicateExecutionPrevented.increment();
                    return false;
                }
                settled = true;
                task.ownerToken = 0L;
                queue.claimed.remove(task.id);
            }
            try {
                task.body.run();
                task.state = State.DONE;
                queue.executed.increment();
                if (task.hasDeadline()) {
                    if (System.nanoTime() <= task.deadlineNanos) {
                        queue.deadlineMet.increment();
                    } else {
                        queue.deadlineMissed.increment();
                    }
                }
                return true;
            } catch (Throwable t) {
                // 含 sneaky-throw 的受检异常：无论 body 如何
                // 抛，claimed reservation 必须结清、状态转
                // FAILED，异常原样暴露给领取方。
                task.state = State.FAILED;
                queue.failed.increment();
                if (t instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (t instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException("Task body threw checked exception", t);
            } finally {
                synchronized (queue.lock) {
                    queue.claimed.remove(task.id);
                }
            }
        }

        /** 不执行直接结清为 ABORTED（关闭/超限时）。 */
        public boolean abort() {
            synchronized (queue.lock) {
                if (!ownsTaskLocked()) {
                    queue.duplicateExecutionPrevented.increment();
                    return false;
                }
                settled = true;
                task.ownerToken = 0L;
                queue.claimed.remove(task.id);
                task.state = State.ABORTED;
                queue.aborted.increment();
                return true;
            }
        }
    }

    private final int capacity;
    private final Object lock = new Object();
    /** QUEUED 任务（lock 保护）。 */
    private final List<Task> queued = new ArrayList<>();
    /** CLAIMED 未结清任务（lock 保护），关停时 abort。 */
    private final Map<Long, Task> claimed = new HashMap<>();
    /** 每 home 调度器已服务计数（公平轮转，lock 保护）。 */
    private final Map<Integer, Long> servedByHome = new HashMap<>();
    private volatile boolean closed;
    /**
     * QUEUED 深度 volatile 镜像（lock 内随增删维护）。
     * spark 实测（031efdf6）：B 层在压测中恒空，但每 region
     * 每 tick 仍 claimNext/depth 抢同一把全局 lock 做空扫描，
     * 4 条 tick 线程在空队列上互相排队。镜像为 0 时领取/深度
     * 查询无锁直接返回 —— 与「领取先于并发 offer」的线性化
     * 等价，任务下一 tick 领取，语义不变。
     */
    private volatile int queuedMirror;

    /** 池是否为空（无锁快判，tick 热路径用）。 */
    public boolean isEmpty() {
        return queuedMirror == 0;
    }

    private final AtomicLong nextId = new AtomicLong();
    private final AtomicLong nextSeq = new AtomicLong();

    private final LongAdder offered = new LongAdder();
    private final LongAdder backpressure = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder claimedCount = new LongAdder();
    private final LongAdder stolen = new LongAdder();
    private final LongAdder executed = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder aborted = new LongAdder();
    private final LongAdder requeued = new LongAdder();
    private final LongAdder deadlineOffered = new LongAdder();
    private final LongAdder deadlineExpired = new LongAdder();
    private final LongAdder deadlineMet = new LongAdder();
    private final LongAdder deadlineMissed = new LongAdder();
    /** §14.4 旧凭证/重复结清被令牌校验拒绝次数。 */
    private final LongAdder duplicateExecutionPrevented = new LongAdder();
    /** 所有权令牌单调分配（lock 内递增亦可，原子保唯一）。 */
    private final AtomicLong nextOwnerToken = new AtomicLong();

    /** 截止时间调度策略（目录按配置注入；默认开启）。 */
    private volatile boolean deadlineEnabled = true;
    private volatile long deadlineUrgencyNanos = 10_000_000L;

    /** 设置截止时间策略：关闭时截止时间被忽略（任务照常执行）。 */
    public void setDeadlinePolicy(final boolean enabled, final long urgencyNanos) {
        this.deadlineEnabled = enabled;
        this.deadlineUrgencyNanos = Math.max(0L, urgencyNanos);
    }

    public DistributedTaskQueue(final int capacity) {
        this.capacity = Math.max(16, capacity);
    }

    /**
     * 提交任务到共享池。
     *
     * @param homeSchedulerId 提交方所属自治调度器（公平/窃取归属）
     * @param regionId        绑定 region；{@link #UNBOUND_REGION} 为无绑定
     * @param assignmentEpoch 提交时 region 的分配 epoch（无绑定传 0）
     */
    public OfferResult offer(final int homeSchedulerId, final long regionId,
                             final long assignmentEpoch,
                             @NotNull final Priority priority,
                             @NotNull final Runnable body) {
        return offer(homeSchedulerId, regionId, assignmentEpoch, priority, 0L, body);
    }

    /**
     * 提交带截止时间的任务（EDF，见文档 §10.2）：
     * {@code deadlineNanos} 为 nanoTime 截止时刻，0 = 无截止。
     * 紧迫窗口内按最早截止优先领取；过期未领在领取扫描时
     * abort 计数、不执行 —— 只对显式带截止时间的任务生效，
     * 调用方以此表达「过期结果无价值/有害」。
     */
    public OfferResult offer(final int homeSchedulerId, final long regionId,
                             final long assignmentEpoch,
                             @NotNull final Priority priority,
                             final long deadlineNanos,
                             @NotNull final Runnable body) {
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(body, "body");
        synchronized (lock) {
            if (closed) {
                rejected.increment();
                return OfferResult.REJECTED;
            }
            if (queued.size() + claimed.size() >= capacity) {
                backpressure.increment();
                return OfferResult.BACKPRESSURE;
            }
            final long effectiveDeadline = deadlineEnabled ? deadlineNanos : 0L;
            queued.add(new Task(nextId.getAndIncrement(), homeSchedulerId, regionId,
                    assignmentEpoch, priority, effectiveDeadline,
                    nextSeq.getAndIncrement(), body));
            queuedMirror = queued.size();
            offered.increment();
            if (effectiveDeadline != 0L) {
                deadlineOffered.increment();
            }
            return OfferResult.ACCEPTED;
        }
    }

    /**
     * 领取一条任务（动态领取语义，见类注释）。
     *
     * @param workerId        领取 worker 标识（诊断/所有权记录）
     * @param homeSchedulerId 领取方所属自治调度器
     * @param regionId        领取方能执行的绑定 region；
     *                        {@link #UNBOUND_REGION} 表示只领无绑定任务
     * @param allowUnbound    是否可领无绑定任务
     * @param allowSteal      是否可领对端 home 的无绑定任务
     *                        （A 层据负载交换决定）
     * @param stealMinDepth   对端积压达到此深度时，即使自己
     *                        有任务也可窃取对端 HIGH 任务；
     *                        自己无任务时窃取不受此阈值限制
     * @return 领取凭证；无可领任务返回 null
     */
    public Claim claimNext(@NotNull final String workerId,
                           final int homeSchedulerId,
                           final long regionId,
                           final boolean allowUnbound,
                           final boolean allowSteal,
                           final int stealMinDepth) {
        return claimNext(workerId, homeSchedulerId, regionId, allowUnbound,
                allowSteal, stealMinDepth, Priority.LOW.rank);
    }

    /**
     * 同 {@link #claimNext(String, int, long, boolean, boolean, int)}，
     * 另带优先级上限：只领取 rank ≤ {@code maxPriorityRank}
     * 的任务（过载降级时传 NORMAL.rank 延期 LOW，见 §10.1）。
     * 扫描前先 purge 已过期截止时间任务（abort 计数）。
     */
    public Claim claimNext(@NotNull final String workerId,
                           final int homeSchedulerId,
                           final long regionId,
                           final boolean allowUnbound,
                           final boolean allowSteal,
                           final int stealMinDepth,
                           final int maxPriorityRank) {
        Objects.requireNonNull(workerId, "workerId");
        if (queuedMirror == 0) {
            return null; // 空池快路径：不抢锁、不扫表
        }
        final long now = System.nanoTime();
        synchronized (lock) {
            if (closed) {
                return null;
            }
            purgeExpiredLocked(now);
            Task best = null;
            boolean bestIsSteal = false;
            for (final Task task : queued) {
                if (task.priority.rank > maxPriorityRank) {
                    continue;
                }
                final boolean bound = !task.isUnbound();
                if (bound && task.regionId != regionId) {
                    continue; // 绑定任务只给该 region 的 tick 载体
                }
                if (!bound && !allowUnbound) {
                    continue;
                }
                // 窃取纪律只管无绑定任务：region 绑定任务的
                // 所有权由 regionId 决定，home 只是提交时归属。
                // region 迁移后 home 已切换，队列里旧 home 的
                // 绑定任务仍必须能被该 region 载体领取（随后
                // epoch 校验重入队），否则迁移即丢任务。
                final boolean steal = !bound
                        && task.homeSchedulerId != homeSchedulerId;
                if (steal && !allowSteal) {
                    continue;
                }
                if (best == null || compareForClaim(task, best, now) < 0) {
                    best = task;
                    bestIsSteal = steal;
                }
            }
            if (best == null) {
                return null;
            }
            if (bestIsSteal) {
                // 窃取纪律：自己有可领任务时，只在对端积压
                // 达到阈值且被窃任务为 HIGH 时才跨 home 领取，
                // 避免负载均衡退化为无序抢占。
                final boolean ownAvailable = queued.stream().anyMatch(t ->
                        t.priority.rank <= maxPriorityRank
                                && t.homeSchedulerId == homeSchedulerId
                                && (t.regionId == regionId
                                || (t.isUnbound() && allowUnbound)));
                if (ownAvailable
                        && (depthForHomeLocked(best.homeSchedulerId) < stealMinDepth
                        || best.priority != Priority.HIGH)) {
                    // 退而领取自己最好的任务
                    best = null;
                    for (final Task task : queued) {
                        if (task.priority.rank > maxPriorityRank) {
                            continue;
                        }
                        if (task.homeSchedulerId != homeSchedulerId) {
                            continue;
                        }
                        if (!task.isUnbound() && task.regionId != regionId) {
                            continue;
                        }
                        if (task.isUnbound() && !allowUnbound) {
                            continue;
                        }
                        if (best == null || compareForClaim(task, best, now) < 0) {
                            best = task;
                        }
                    }
                    if (best == null) {
                        return null;
                    }
                    bestIsSteal = false;
                }
            }
            queued.remove(best);
            queuedMirror = queued.size();
            best.state = State.CLAIMED;
            best.claimedBy = workerId;
            best.ownerToken = nextOwnerToken.incrementAndGet();
            claimed.put(best.id, best);
            servedByHome.merge(best.homeSchedulerId, 1L, Long::sum);
            claimedCount.increment();
            if (bestIsSteal) {
                stolen.increment();
            }
            return new Claim(this, best, best.ownerToken);
        }
    }

    /**
     * 领取选择序：有效优先级（aging 提升）→ home 已服务
     * 计数（公平轮转）→ 入队序（FIFO）。
     */
    /** purge 过期截止时间任务：abort 计数，永不执行过期任务。 */
    private void purgeExpiredLocked(final long now) {
        if (!deadlineEnabled) {
            return;
        }
        final var it = queued.iterator();
        while (it.hasNext()) {
            final Task task = it.next();
            if (task.hasDeadline() && now > task.deadlineNanos) {
                it.remove();
                queuedMirror = queued.size();
                task.state = State.ABORTED;
                aborted.increment();
                deadlineExpired.increment();
            }
        }
    }

    private int compareForClaim(final Task a, final Task b, final long now) {
        // EDF：紧迫窗口内的截止时间任务优先，按最早截止排序；
        // 窗口外不抢占正常优先级/公平序，避免远期截止任务饿死他人。
        final boolean aUrgent = a.hasDeadline()
                && a.deadlineNanos - now <= deadlineUrgencyNanos;
        final boolean bUrgent = b.hasDeadline()
                && b.deadlineNanos - now <= deadlineUrgencyNanos;
        if (aUrgent != bUrgent) {
            return aUrgent ? -1 : 1;
        }
        if (aUrgent) {
            final int byDeadline = Long.compare(a.deadlineNanos, b.deadlineNanos);
            if (byDeadline != 0) {
                return byDeadline;
            }
        }
        final int byPriority = Integer.compare(effectiveRank(a, now), effectiveRank(b, now));
        if (byPriority != 0) {
            return byPriority;
        }
        final long servedA = servedByHome.getOrDefault(a.homeSchedulerId, 0L);
        final long servedB = servedByHome.getOrDefault(b.homeSchedulerId, 0L);
        final int byFairness = Long.compare(servedA, servedB);
        if (byFairness != 0) {
            return byFairness;
        }
        return Long.compare(a.seq, b.seq);
    }

    private static int effectiveRank(final Task task, final long now) {
        final int rank = task.priority.rank;
        if (rank > 0 && now - task.enqueuedNanos > AGING_NANOS) {
            return rank - 1; // aging：防低优先级饿死（公平性下限）
        }
        return rank;
    }

    /**
     * epoch 校验不通过时以新 epoch 重入队（region 迁移后
     * 旧 epoch 任务不丢、不重复执行）。重入队次数超限
     * （{@code maxRequeues}）则 abort 并计数。
     *
     * @return true = 已重入队；false = 已 abort 结清
     */
    public boolean requeue(@NotNull final Claim claim, final long newAssignmentEpoch,
                           final int maxRequeues) {
        Objects.requireNonNull(claim, "claim");
        synchronized (lock) {
            final Task task = claim.task;
            if (!claim.ownsTaskLocked()) {
                duplicateExecutionPrevented.increment();
                return false;
            }
            claim.settled = true;
            task.ownerToken = 0L;
            claimed.remove(task.id);
            if (closed || task.requeues >= maxRequeues) {
                task.state = State.ABORTED;
                aborted.increment();
                return false;
            }
            task.requeues++;
            task.assignmentEpoch = newAssignmentEpoch;
            task.claimedBy = null;
            task.state = State.QUEUED;
            queued.add(task);
            queuedMirror = queued.size();
            requeued.increment();
            return true;
        }
    }

    /** 当前 QUEUED 深度。 */
    public int depth() {
        return queuedMirror;
    }

    public int depthForHome(final int homeSchedulerId) {
        if (queuedMirror == 0) {
            return 0;
        }
        synchronized (lock) {
            return depthForHomeLocked(homeSchedulerId);
        }
    }

    private int depthForHomeLocked(final int homeSchedulerId) {
        int depth = 0;
        for (final Task task : queued) {
            if (task.homeSchedulerId == homeSchedulerId) {
                depth++;
            }
        }
        return depth;
    }

    public int depthForRegion(final long regionId) {
        if (queuedMirror == 0) {
            return 0;
        }
        synchronized (lock) {
            int depth = 0;
            for (final Task task : queued) {
                if (task.regionId == regionId) {
                    depth++;
                }
            }
            return depth;
        }
    }

    public boolean isClosed() {
        return closed;
    }

    /** 关闭：QUEUED 与 CLAIMED 未结清任务全部 abort 计数。幂等。 */
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            for (final Task task : queued) {
                task.state = State.ABORTED;
                aborted.increment();
            }
            queued.clear();
            queuedMirror = 0;
            for (final Task task : claimed.values()) {
                task.state = State.ABORTED;
                task.ownerToken = 0L;
                aborted.increment();
            }
            claimed.clear();
        }
    }

    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        synchronized (lock) {
            stats.put("task_queue_depth", queued.size());
            stats.put("task_queue_claimed", claimed.size());
            stats.put("task_queue_capacity", capacity);
            stats.put("task_queue_closed", closed);
        }
        stats.put("task_offered", offered.sum());
        stats.put("task_backpressure", backpressure.sum());
        stats.put("task_rejected", rejected.sum());
        stats.put("task_claimed", claimedCount.sum());
        stats.put("task_stolen", stolen.sum());
        stats.put("task_executed", executed.sum());
        stats.put("task_failed", failed.sum());
        stats.put("task_aborted", aborted.sum());
        stats.put("task_requeued", requeued.sum());
        stats.put("task_deadline_offered", deadlineOffered.sum());
        stats.put("task_deadline_expired", deadlineExpired.sum());
        stats.put("task_duplicate_execution_prevented",
                duplicateExecutionPrevented.sum());
        stats.put("task_deadline_met", deadlineMet.sum());
        stats.put("task_deadline_missed", deadlineMissed.sum());
        return stats;
    }

    /** 测试/诊断：QUEUED 任务按领取序快照（不改变状态）。 */
    List<Task> queuedSnapshot() {
        synchronized (lock) {
            final long now = System.nanoTime();
            final List<Task> copy = new ArrayList<>(queued);
            copy.sort(Comparator.comparingInt(t -> effectiveRank(t, now)));
            return copy;
        }
    }
}
