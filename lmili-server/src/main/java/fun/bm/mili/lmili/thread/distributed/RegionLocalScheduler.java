package fun.bm.mili.lmili.thread.distributed;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Region 本地调度器 —— 分布式协调调度下的自治调度单元。
 *
 * <p>每个 region 一份，拥有并只拥有自己的协调状态：</p>
 * <ul>
 *   <li><b>epoch</b>：本地 tick 计数，每 tick 入口在租约内递增；
 *       跨 region 消息以目标 epoch 判超龄，不依赖任何全局时钟。</li>
 *   <li><b>租约（lease）</b>：tick 入口 CAS 认领（owner 线程 +
 *       epoch），只有租约持有者能 drain 邮箱/本地队列并推进
 *       phase；认领失败（同 region 并发 tick，正常不应发生）
 *       时 fail-safe：照常跑 phase 本体，但不 drain 邮箱，
 *       避免两条线程并发 commit 同一邮箱。租约不跨 tick
 *       持有，不引入跨 region 锁序。</li>
 *   <li><b>本地优先级队列</b>：本 region 的本地任务按优先级
 *       在 tick 边界执行（有界、每 tick 有 drain 预算）。</li>
 *   <li><b>邮箱（mailbox）</b>：跨 region 消息的有界 FIFO；
 *       prepare 只入队校验，commit 在本 region tick 边界、
 *       租约内、phase 本体之前执行 —— 与旧 deferred op
 *       「目标 owner tick 线程执行」的语义对齐。</li>
 *   <li><b>重试 outbox</b>：prepare 遇背压时消息留在发送方
 *       本地，下一 tick 重投；超重试上限显式 abort 计数。</li>
 *   <li><b>去重集</b>：有界 (source,seq) 已见集，保证背压
 *       重试/重复投递不重复执行。</li>
 * </ul>
 *
 * <p>本类不创建任何线程：tick 载体仍是既有 region tick 线程，
 * phase 本体内部的 slice 并行仍走既有 slice worker 池
 * （执行载体，不是协调者 —— 分区/公平队列不做跨 region
 * 排序决策，见 DISTRIBUTED-SCHEDULING.md §5）。</p>
 *
 * <p>线程模型：{@link #offerPrepare} / {@link #submitLocal}
 * 任意线程可调用；{@link #executeTickPhases} 必须由本 region
 * 的 tick 线程调用（与旧 phase DAG 入口同一约束）。</p>
 *
 * <p>三层架构中的定位：本类是 region 单元，归属某个自治
 * 调度器（A 层 {@link AutonomousScheduler}）管理；本地任务
 * 经分布式任务队列（B 层 {@link DistributedTaskQueue}）
 * 提交与领取，region 迁移（C 层再平衡）时本对象整体
 * 转移归属，邮箱/重试/epoch 原样保留，消息不丢。</p>
 */
public final class RegionLocalScheduler {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 本地任务优先级（数值小者先执行，同级 FIFO）。 */
    public enum LocalPriority {
        /** 跨 region commit 之后、phase 之前必须落地的本地任务。 */
        HIGH(0),
        NORMAL(1),
        LOW(2);

        final int rank;

        LocalPriority(final int rank) {
            this.rank = rank;
        }
    }

    private record LocalTask(LocalPriority priority, long seq,
                             long deadlineNanos, Runnable body)
            implements Comparable<LocalTask> {
        @Override
        public int compareTo(@NotNull final LocalTask other) {
            final int byPriority = Integer.compare(priority.rank, other.priority.rank);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }
    }

    /** 去重集上限（每 region）：超出淘汰最旧条目。 */
    private static final int SEEN_CAPACITY = 8192;

    public final long regionId;

    private final int mailboxCapacity;
    private final int retryCapacity;
    private final int drainBudgetPerTick;
    private final int maxMessageAgeEpochs;
    private final int maxRetryAttempts;

    /**
     * 本地 epoch：只由租约持有线程在 tick 入口递增，
     * volatile 读供消息打戳/超龄判定。原 AtomicLong 的
     * incrementAndGet 是全序 RMW，每 region 每 tick 一次；
     * 单写者下 volatile 写等价且无原子竞争。
     */
    private volatile long epoch;
    private final AtomicLong nextSeq = new AtomicLong();
    private final AtomicLong nextLocalSeq = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** 租约持有线程；null = 无人持有。tick 入口 CAS 认领/释放，无监视器。 */
    private final AtomicReference<Thread> leaseOwner = new AtomicReference<>();
    /** 重试/本地队列深度 volatile 镜像（各自锁内维护），空时 tick 快路径跳过 drain。 */
    private volatile int retryCount;
    /** 邮箱深度计数（offer/poll 后维护），免 ABQ.size()/isEmpty() 的锁。 */
    private final AtomicInteger mailboxCount = new AtomicInteger();
    private volatile int localCount;
    private volatile long leaseEpoch = -1L;

    private final ArrayBlockingQueue<RegionMessage> mailbox;
    /** 发送方重试队列（背压保留）。synchronized(this.retryOutbox) 保护。 */
    private final ArrayDeque<RegionMessage> retryOutbox = new ArrayDeque<>();
    /** 本地优先级队列。synchronized(this.localQueue) 保护。 */
    private final PriorityQueue<LocalTask> localQueue = new PriorityQueue<>();
    /**
     * (source,seq) 去重集：幂等键 → 已接受信封（弱引用，
     * 不延长 payload 生命周期）。synchronized(this.seen) 保护。
     * 记录信封身份是为了区分「同一信封重复投递」（背压重试
     * 竞态，信封已在邮箱中，只返回 DUPLICATE、绝不能改其
     * 状态，否则 commit 的 CAS 失败、payload 永不执行）与
     * 「不同信封同幂等键」（标记该副本 DUPLICATE 结清）。
     */
    private final LinkedHashMap<Long, WeakReference<RegionMessage>> seen =
            new LinkedHashMap<>();

    // ---- 计数（LongAdder，stats 读取时 sum；静止态可对账）----
    private final LongAdder ticksExecuted = new LongAdder();
    private final LongAdder leaseConflicts = new LongAdder();
    private final LongAdder preparedAccepted = new LongAdder();
    private final LongAdder preparedDuplicates = new LongAdder();
    private final LongAdder preparedBackpressure = new LongAdder();
    private final LongAdder preparedRejected = new LongAdder();
    private final LongAdder committed = new LongAdder();
    private final LongAdder abortedStale = new LongAdder();
    private final LongAdder abortedFailed = new LongAdder();
    private final LongAdder abortedOnClose = new LongAdder();
    private final LongAdder retryQueued = new LongAdder();
    private final LongAdder retryAborted = new LongAdder();
    private final LongAdder retryRejectedFull = new LongAdder();
    private final LongAdder staleTaskEpoch = new LongAdder();
    private final LongAdder localSubmitted = new LongAdder();
    private final LongAdder localExecuted = new LongAdder();
    private final LongAdder localRejected = new LongAdder();
    private final LongAdder overloadTicks = new LongAdder();
    private final LongAdder lowDeferred = new LongAdder();
    private final LongAdder overloadUnboundSkipped = new LongAdder();
    private final LongAdder localDeadlineExpired = new LongAdder();
    /** hybrid commit 门：被水位扣住的 tick 数 / 逃生阀强制放行数。 */
    private final LongAdder commitGateHeld = new LongAdder();
    private final LongAdder commitGateForced = new LongAdder();
    /** §14.2 过期帧许可被拒绝次数（序号/计划代号落后）。 */
    private final LongAdder stalePermitsRejected = new LongAdder();
    /** §14.5 经独立通道上递的异常次数。 */
    private final LongAdder exceptionsReported = new LongAdder();

    // ---- 过载保护策略（目录按配置注入，见文档 §10.1）----
    private volatile boolean overloadEnabled = true;
    private volatile long tickBudgetNanos = 40_000_000L;
    private volatile int overloadDrainPercent = 25;

    /** 设置过载保护策略（tick EMA 阈值与过载 drain 保留比例）。 */
    public void configureOverload(final boolean enabled,
                                  final long tickBudgetNanos,
                                  final int drainPercent) {
        this.overloadEnabled = enabled;
        this.tickBudgetNanos = Math.max(1_000_000L, tickBudgetNanos);
        this.overloadDrainPercent = Math.max(1, Math.min(drainPercent, 100));
    }

    /**
     * 本地过载判定：tick 耗时 EMA 超预算（EMA 为 0 =
     * 尚无样本，不过载）。纯 distributed 的决策点；
     * hybrid 下决策上递骨架（§13），此处只供 stats 与
     * 纯 distributed 路径，tick 热路径不再调用。
     */
    public boolean isOverloaded() {
        return overloadEnabled && tickEmaNanos > tickBudgetNanos;
    }

    /** 本 tick 有效 drain 预算：过载时按比例缩减，下限 16 防饿死。 */
    int effectiveDrainBudget() {
        if (!isOverloaded()) {
            return drainBudgetPerTick;
        }
        return Math.max(16, drainBudgetPerTick * overloadDrainPercent / 100);
    }

    /**
     * 本 tick drain 预算：hybrid 许可下直接用骨架下发的
     * 最终预算（全局规模/积压加成/过载上限已由骨架
     * 一次算完，§13），不再本地判过载取 min；许可为空
     * （纯 distributed）时用本地过载口径，行为不变。
     */
    int effectiveDrainBudget(final UnifiedFrameSkeleton.FramePermit permit) {
        return permit == null ? effectiveDrainBudget()
                : Math.max(1, permit.drainBudget);
    }

    /**
     * 上行报告（hybrid 骨架 endFrame 每 tick 上递一次）：
     * 只报决策必需的原始量——积压、tick EMA 原始值、
     * 背压累计、home 调度器 id。过载等判断由骨架做，
     * 不在此预判；commit/gate 累计不参与决策，不上递。
     */
    public UnifiedFrameSkeleton.RegionReport coordinationSnapshot() {
        return new UnifiedFrameSkeleton.RegionReport(
                mailboxCount.get(), retrySize(), localCount,
                tickEmaNanos, preparedBackpressure.sum(),
                homeSchedulerId,
                nextReportSeq.incrementAndGet(),
                lastPermitPlanGeneration);
    }

    /** 目录因本 region 过载暂停无绑定领取时记账。 */
    public void noteOverloadUnboundSkipped() {
        overloadUnboundSkipped.increment();
    }

    public RegionLocalScheduler(final long regionId,
                                final int mailboxCapacity,
                                final int retryCapacity,
                                final int drainBudgetPerTick,
                                final int maxMessageAgeEpochs,
                                final int maxRetryAttempts) {
        this.regionId = regionId;
        this.mailboxCapacity = Math.max(1, mailboxCapacity);
        this.retryCapacity = Math.max(1, retryCapacity);
        this.drainBudgetPerTick = Math.max(1, drainBudgetPerTick);
        this.maxMessageAgeEpochs = Math.max(1, maxMessageAgeEpochs);
        this.maxRetryAttempts = Math.max(1, maxRetryAttempts);
        this.mailbox = new ArrayBlockingQueue<>(this.mailboxCapacity);
    }

    /** 当前 epoch（已开始的 tick 数）。 */
    public long epoch() {
        return epoch;
    }

    public boolean isClosed() {
        return closed.get();
    }

    // ---- 三层接入：B 层任务队列归属 + 负载计量 ----
    /** B 层共享任务池；null = 未接入（独立运行/单测，走本地队列）。 */
    private volatile DistributedTaskQueue taskQueue;
    private volatile int homeSchedulerId = -1;
    /** §14.2 上行报告单调序号（每份快照递增）。 */
    private final AtomicLong nextReportSeq = new AtomicLong();
    /** 最近执行帧许可的序号/计划代号（过期许可判定）。 */
    private volatile long lastPermitSeq;
    private volatile long lastPermitPlanGeneration = -1L;
    /**
     * §14.5 异常独立通道（目录装配注入骨架 reportException）：
     * commit/本地/B 层任务异常不经报告合并、立即上递。
     * null = 未接入（纯 distributed 独立运行），异常仍
     * 本地计数与日志。
     */
    private volatile java.util.function.Consumer<
            UnifiedFrameSkeleton.ExceptionKind> exceptionReporter;

    /** 接入异常独立通道（目录创建单元时注入）。 */
    public void setExceptionReporter(
            final java.util.function.Consumer<
                    UnifiedFrameSkeleton.ExceptionKind> reporter) {
        this.exceptionReporter = reporter;
    }

    /** 上递异常（通道故障不掩盖原始异常）。 */
    private void reportException(
            final UnifiedFrameSkeleton.ExceptionKind kind) {
        exceptionsReported.increment();
        final var reporter = exceptionReporter;
        if (reporter != null) {
            try {
                reporter.accept(kind);
            } catch (Throwable ignored) {
                // 异常通道自身故障只计数（已计），不向上抛
            }
        }
    }
    /** C 层分配 epoch：迁移时递增，队列任务以此校验所有权。 */
    private volatile long assignmentEpoch;
    /** tick 耗时 EMA（纳秒），A/C 层负载交换的计量源。 */
    private volatile long tickEmaNanos;
    private volatile long lastTickNanos;

    /**
     * 接入 B 层任务队列（A 层分配/迁移 region 时调用）。
     * 此后 submitLocal 走共享池，tick 边界由本 region 的
     * tick 载体领取执行；迁移只更新 home/epoch，队列中
     * 旧 epoch 任务领取时校验并以新 epoch 重入队，不丢。
     */
    public void attachTaskQueue(@NotNull final DistributedTaskQueue queue,
                                final int homeSchedulerId,
                                final long assignmentEpoch) {
        this.taskQueue = Objects.requireNonNull(queue, "queue");
        this.homeSchedulerId = homeSchedulerId;
        this.assignmentEpoch = assignmentEpoch;
    }

    public int homeSchedulerId() {
        return homeSchedulerId;
    }

    public long assignmentEpoch() {
        return assignmentEpoch;
    }

    public long tickEmaNanos() {
        return tickEmaNanos;
    }

    public long lastTickNanos() {
        return lastTickNanos;
    }

    public int localQueueSize() {
        return localCount;
    }

    /** 本 region 负载快照（A 层 publishLoad 汇总用）。 */
    public LoadSnapshot.RegionLoad loadSnapshot() {
        final DistributedTaskQueue queue = taskQueue;
        return new LoadSnapshot.RegionLoad(regionId, tickEmaNanos, lastTickNanos,
                mailboxCount.get(), retrySize(),
                localQueueSize() + (queue == null ? 0 : queue.depthForRegion(regionId)));
    }

    /**
     * 构造一条以本 region 为发送方的跨 region 消息
     * （seq/epoch 由本调度器本地分配，无全局协调）。
     */
    public RegionMessage newMessage(final long targetRegionId,
                                    @NotNull final RegionMessage.Kind kind,
                                    final String label,
                                    @NotNull final Runnable payload) {
        return new RegionMessage(regionId, targetRegionId,
                nextSeq.getAndIncrement(), epoch, kind, label, payload);
    }

    /**
     * prepare：目标侧接受一条跨 region 消息（任意线程调用）。
     *
     * <p>只做去重 + 有界入队 + 记录目标 epoch，不执行 payload、
     * 不触碰世界状态。邮箱满返回 BACKPRESSURE（发送方保留
     * 重试），已关闭返回 REJECTED。</p>
     */
    public RegionMessage.PrepareResult offerPrepare(@NotNull final RegionMessage message) {
        Objects.requireNonNull(message, "message");
        if (message.targetRegionId != regionId) {
            preparedRejected.increment();
            return RegionMessage.PrepareResult.REJECTED;
        }
        if (closed.get()) {
            preparedRejected.increment();
            return RegionMessage.PrepareResult.REJECTED;
        }
        final long dedupeKey = dedupeKey(message.sourceRegionId, message.seq);
        // 去重判定 + 入队 + 登记在同一临界区内完成（mailbox.offer
        // 非阻塞）：并发重复 prepare 不会双双入队。
        synchronized (seen) {
            final WeakReference<RegionMessage> prior = seen.get(dedupeKey);
            if (prior != null) {
                if (prior.get() != message) {
                    // 不同信封同幂等键：标记该副本结清。
                    // 同一信封（已在邮箱等待 commit）绝不能改
                    // 状态，否则 commit CAS 失败、payload 丢失。
                    message.markDuplicate();
                }
                preparedDuplicates.increment();
                return RegionMessage.PrepareResult.DUPLICATE;
            }
            message.markPreparedAt(epoch);
            if (!mailbox.offer(message)) {
                // 背压：不登记去重 —— 重试时同一信封必须能再次 prepare。
                preparedBackpressure.increment();
                return RegionMessage.PrepareResult.BACKPRESSURE;
            }
            mailboxCount.incrementAndGet();
            seen.put(dedupeKey, new WeakReference<>(message));
            while (seen.size() > SEEN_CAPACITY) {
                final var it = seen.keySet().iterator();
                it.next();
                it.remove();
            }
        }
        preparedAccepted.increment();
        return RegionMessage.PrepareResult.ACCEPTED;
    }

    private static long dedupeKey(final long sourceRegionId, final long seq) {
        // source/seq 均为非负单调量级，混合后碰撞只会造成
        // 「误判重复」—— 用 splitmix 风格混合把碰撞率压到可忽略，
        // 且误判方向是丢弃一条消息并计数，不是重复执行。
        long h = sourceRegionId * 0x9E3779B97F4A7C15L ^ (seq + 0x9E3779B97F4A7C15L);
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    /**
     * 背压保留：把未被目标接受的消息留进本地重试队列。
     *
     * @return true = 已保留（下一 tick 重投）；false = 重试队列
     *         已满，消息被显式拒绝（计数，调用方应记录）
     */
    public boolean enqueueRetry(@NotNull final RegionMessage message) {
        synchronized (retryOutbox) {
            if (closed.get() || retryOutbox.size() >= retryCapacity) {
                retryRejectedFull.increment();
                message.abort();
                return false;
            }
            retryOutbox.addLast(message);
            retryCount = retryOutbox.size();
            retryQueued.increment();
            return true;
        }
    }

    /**
     * 提交本地任务（任意线程）：在本 region 下一 tick 边界、
     * 邮箱 commit 之后、phase 本体之前按优先级执行。
     *
     * @return false = 已关闭或本地队列已满（有界，防洪泛）
     */
    public boolean submitLocal(@NotNull final LocalPriority priority,
                               @NotNull final Runnable body) {
        return submitLocal(priority, 0L, body);
    }

    /**
     * 提交带截止时间的本地任务（§10.2）：deadlineNanos 为
     * nanoTime 截止时刻，0 = 无截止。过期未执行 abort 计数。
     */
    public boolean submitLocal(@NotNull final LocalPriority priority,
                               final long deadlineNanos,
                               @NotNull final Runnable body) {
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(body, "body");
        final DistributedTaskQueue queue = taskQueue;
        if (queue != null) {
            // B 层：本地任务进共享池，带 region 绑定与分配
            // epoch，tick 边界由本 region 载体领取（见
            // drainLocalQueue）。背压/关闭显式拒绝计数。
            if (closed.get()) {
                localRejected.increment();
                return false;
            }
            final DistributedTaskQueue.OfferResult result = queue.offer(
                    homeSchedulerId, regionId, assignmentEpoch,
                    DistributedTaskQueue.Priority.valueOf(priority.name()),
                    deadlineNanos, body);
            if (result == DistributedTaskQueue.OfferResult.ACCEPTED) {
                localSubmitted.increment();
                return true;
            }
            localRejected.increment();
            return false;
        }
        synchronized (localQueue) {
            if (closed.get() || localQueue.size() >= mailboxCapacity) {
                localRejected.increment();
                return false;
            }
            localQueue.offer(new LocalTask(priority, nextLocalSeq.getAndIncrement(),
                    deadlineNanos, body));
            localCount = localQueue.size();
            localSubmitted.increment();
            return true;
        }
    }

    /**
     * 本 region 一 tick 的本地协调入口（tick 线程调用）：
     * 认领租约 → epoch 递增 → 重投背压消息 → commit 邮箱
     * （预算内）→ 本地优先级任务（预算内）→ chunk/entity/
     * block-entity phase 本体（本地顺序，与旧串行屏障等价）
     * → 释放租约。
     *
     * <p>phase 本体抛异常时租约仍释放、异常向上抛（与旧 DAG
     * 路径一致，不吞 tick 异常）。邮箱 commit 的单条异常只
     * abort 该条并计数，不阻断本 tick。</p>
     *
     * @param router 背压重试的投递口（目录路由；测试可注入）
     */
    public void executeTickPhases(@NotNull final Runnable chunkPhase,
                                  @NotNull final Runnable entityPhase,
                                  @NotNull final Runnable blockEntityPhase,
                                  @NotNull final RegionDirectory router) {
        executeTickPhases(chunkPhase, entityPhase, blockEntityPhase, router, null);
    }

    /**
     * hybrid 模式入口：同上，但在本帧许可（顶层骨架下发）
     * 约束内推进——drain/LOW 用许可的最终判定（不再本地
     * 判过载，§13）、邮箱 commit 过水位门、phase 推进
     * 逐段上报骨架。phase 本体与顺序与纯 distributed
     * 完全相同，许可只管协调节奏。permit 为 null 时即
     * 纯 distributed（本地过载判定原样保留）。
     */
    public void executeTickPhases(@NotNull final Runnable chunkPhase,
                                  @NotNull final Runnable entityPhase,
                                  @NotNull final Runnable blockEntityPhase,
                                  @NotNull final RegionDirectory router,
                                  UnifiedFrameSkeleton.FramePermit permit) {
        // §14.2 过期许可拒绝：序号或计划代号落后于已执行
        // 许可时不按旧预算/水位执行（phase 本体照常，
        // 协调面回退本地口径），计数暴露。同一许可重复
        // 使用（序号相等）同样拒绝。
        if (permit != null && (permit.permitSeq <= lastPermitSeq
                || permit.planGeneration < lastPermitPlanGeneration)) {
            stalePermitsRejected.increment();
            permit = null;
        } else if (permit != null) {
            lastPermitSeq = permit.permitSeq;
            lastPermitPlanGeneration = permit.planGeneration;
        }
        Objects.requireNonNull(chunkPhase, "chunkPhase");
        Objects.requireNonNull(entityPhase, "entityPhase");
        Objects.requireNonNull(blockEntityPhase, "blockEntityPhase");
        Objects.requireNonNull(router, "router");

        final Thread current = Thread.currentThread();
        final long tickStartNanos = System.nanoTime();
        final boolean leaseHeld = claimLease(current);
        // 过载计数：hybrid 听骨架判定（permit），纯
        // distributed 本地判定，行为不变。
        if (permit != null ? permit.overloaded : isOverloaded()) {
            overloadTicks.increment();
        }
        try {
            if (permit != null) {
                permit.reportPhase(UnifiedFrameSkeleton.Phase.COMMIT);
            }
            if (leaseHeld) {
                epoch++;
                // 空快路径：邮箱/重试/本地/B 层全空时（压测常态，
                // spark 实测协调自耗时仅 0.7s/316s，贵在每 tick
                // 的锁与扫描）跳过全部 drain 调用，只跑 phase。
                if (retryCount > 0) {
                    retryOutbox(router, permit);
                }
                if (mailboxCount.get() > 0) {
                    commitMailbox(permit);
                }
                drainLocalQueue(permit);
            } else {
                // 同 region 并发 tick（不应发生）：不 drain 邮箱，
                // 只跑 phase 本体，避免并发 commit；计数暴露。
                // COMMIT phase 槽位仍上报（已消费），骨架序不乱。
                leaseConflicts.increment();
                reportException(
                        UnifiedFrameSkeleton.ExceptionKind.LEASE_CONFLICT);
                LOGGER.warn("[DistributedScheduling] Lease conflict on region #{} "
                        + "(owner={}, current={}); mailbox drain skipped this tick",
                        regionId, leaseOwner.get(), current.getName());
            }
            if (permit != null) {
                permit.reportPhase(UnifiedFrameSkeleton.Phase.CHUNK);
            }
            chunkPhase.run();
            if (permit != null) {
                permit.reportPhase(UnifiedFrameSkeleton.Phase.ENTITY);
            }
            entityPhase.run();
            if (permit != null) {
                permit.reportPhase(UnifiedFrameSkeleton.Phase.BLOCK_ENTITY);
            }
            blockEntityPhase.run();
            ticksExecuted.increment();
        } finally {
            // 负载计量：tick 耗时 EMA 供 A/C 层负载交换。
            // 只写 volatile，不加锁、不进 phase 热路径内部。
            final long elapsed = System.nanoTime() - tickStartNanos;
            lastTickNanos = elapsed;
            final long ema = tickEmaNanos;
            tickEmaNanos = ema == 0 ? elapsed : ema + ((elapsed - ema) >> 3);
            if (leaseHeld) {
                releaseLease(current);
            }
        }
    }

    private boolean claimLease(final Thread current) {
        final Thread owner = leaseOwner.get();
        if (owner == current) {
            leaseEpoch = epoch + 1;
            return true;
        }
        if (owner == null && leaseOwner.compareAndSet(null, current)) {
            leaseEpoch = epoch + 1;
            return true;
        }
        return false;
    }

    private void releaseLease(final Thread current) {
        if (leaseOwner.compareAndSet(current, null)) {
            leaseEpoch = -1L;
        }
    }

    /** 重投背压消息：每 tick 至多 drainBudget 条，仍背压则留队。 */
    private void retryOutbox(final RegionDirectory router,
                             final UnifiedFrameSkeleton.FramePermit permit) {
        int budget = effectiveDrainBudget(permit);
        while (budget-- > 0) {
            final RegionMessage message;
            synchronized (retryOutbox) {
                message = retryOutbox.pollFirst();
                retryCount = retryOutbox.size();
            }
            if (message == null) {
                return;
            }
            if (message.incrementAttempts() > maxRetryAttempts) {
                message.abort();
                retryAborted.increment();
                LOGGER.warn("[DistributedScheduling] Cross-region message aborted "
                        + "after {} retries: {}", maxRetryAttempts, message);
                continue;
            }
            final RegionMessage.PrepareResult result = router.routePrepare(message);
            switch (result) {
                case ACCEPTED, DUPLICATE -> {
                    // 已结清（接受或目标已见过），不再保留。
                }
                case BACKPRESSURE -> {
                    synchronized (retryOutbox) {
                        retryOutbox.addLast(message);
                        retryCount = retryOutbox.size();
                    }
                    // 目标仍满：本 tick 不再重试其余消息，
                    // 避免对同一满邮箱空转（其余消息多半同目标）。
                    return;
                }
                case REJECTED -> {
                    message.abort();
                    retryAborted.increment();
                }
            }
        }
    }

    /**
     * commit 邮箱：预算内 FIFO，超龄 abort，单条异常不阻断。
     * hybrid 许可下先过 commit 门：队首消息源帧号超过
     * 骨架水位时整队暂停（保 FIFO，不跳队），等待超
     * 逃生阀 epoch 数则强制放行 —— 有界偏斜一致性，
     * 永不无限期扣留。
     */
    private void commitMailbox(final UnifiedFrameSkeleton.FramePermit permit) {
        int budget = effectiveDrainBudget(permit);
        final long currentEpoch = epoch;
        while (budget > 0) {
            final RegionMessage head = mailbox.peek();
            if (head == null) {
                return;
            }
            if (permit != null && !permit.commitAllowed(head.sourceFrame())) {
                final long preparedAt = head.preparedTargetEpoch();
                final long waited = preparedAt < 0 ? 0 : currentEpoch - preparedAt;
                if (waited <= permit.commitGateForceAgeEpochs) {
                    commitGateHeld.increment();
                    return;
                }
                commitGateForced.increment();
            }
            final RegionMessage message = mailbox.poll();
            if (message == null) {
                return;
            }
            budget--;
            mailboxCount.decrementAndGet();
            final long preparedAt = message.preparedTargetEpoch();
            if (preparedAt >= 0 && currentEpoch - preparedAt > maxMessageAgeEpochs) {
                if (message.abort()) {
                    abortedStale.increment();
                    LOGGER.warn("[DistributedScheduling] Stale cross-region message "
                            + "aborted (age {} epochs > {}): {}",
                            currentEpoch - preparedAt, maxMessageAgeEpochs, message);
                }
                continue;
            }
            try {
                if (message.commit()) {
                    committed.increment();
                }
            } catch (Throwable t) {
                abortedFailed.increment();
                reportException(
                        UnifiedFrameSkeleton.ExceptionKind.MAILBOX_COMMIT);
                LOGGER.error("[DistributedScheduling] Cross-region message commit "
                        + "failed on region #{}: {}", regionId, message, t);
            }
        }
    }

    private void drainLocalQueue(final UnifiedFrameSkeleton.FramePermit permit) {
        final DistributedTaskQueue queue = taskQueue;
        if (queue != null && !queue.isEmpty()) {
            drainDistributedTasks(queue, permit);
        }
        if (localCount == 0) {
            return;
        }
        // LOW 准入：hybrid 听许可最终判定，纯 distributed
        // 本地过载判定时延期（§13）。
        final boolean lowAdmitted = permit != null
                ? permit.lowTasksAdmitted : !isOverloaded();
        int budget = effectiveDrainBudget(permit);
        while (budget-- > 0) {
            final LocalTask task;
            synchronized (localQueue) {
                final LocalTask head = localQueue.peek();
                if (head != null && !lowAdmitted
                        && head.priority() == LocalPriority.LOW) {
                    // LOW 延期到负载回落/骨架放行，不丢弃。
                    lowDeferred.increment();
                    return;
                }
                task = localQueue.poll();
                localCount = localQueue.size();
            }
            if (task == null) {
                return;
            }
            if (task.deadlineNanos() != 0L
                    && System.nanoTime() > task.deadlineNanos()) {
                localDeadlineExpired.increment();
                continue;
            }
            try {
                task.body().run();
                localExecuted.increment();
            } catch (Throwable t) {
                reportException(
                        UnifiedFrameSkeleton.ExceptionKind.LOCAL_TASK);
                LOGGER.error("[DistributedScheduling] Local task failed on region #{}",
                        regionId, t);
            }
        }
    }

    /**
     * B 层领取：tick 载体从共享池领取绑定本 region 的任务
     * （预算内）。epoch 校验：任务 epoch 与当前分配 epoch
     * 不符（region 已迁移）时以新 epoch 重入队，本 tick
     * 不执行 —— 所有权转移期间任务不丢、不重复执行。
     */
    private void drainDistributedTasks(final DistributedTaskQueue queue,
                                       UnifiedFrameSkeleton.FramePermit permit) {
        int budget = effectiveDrainBudget(permit);
        final boolean lowAdmitted = permit != null
                ? permit.lowTasksAdmitted : !isOverloaded();
        while (budget-- > 0) {
            final int maxRank = lowAdmitted
                    ? DistributedTaskQueue.Priority.LOW.rank
                    : DistributedTaskQueue.Priority.NORMAL.rank;
            final DistributedTaskQueue.Claim claim = queue.claimNext(
                    Thread.currentThread().getName(), homeSchedulerId,
                    regionId, false, false, Integer.MAX_VALUE, maxRank);
            if (claim == null) {
                return;
            }
            if (claim.task.assignmentEpoch() != assignmentEpoch) {
                staleTaskEpoch.increment();
                queue.requeue(claim, assignmentEpoch, 16);
                continue;
            }
            try {
                if (claim.execute()) {
                    localExecuted.increment();
                }
            } catch (Throwable t) {
                reportException(
                        UnifiedFrameSkeleton.ExceptionKind.DISTRIBUTED_TASK);
                LOGGER.error("[DistributedScheduling] Distributed task failed "
                        + "on region #{}", regionId, t);
            }
        }
    }

    /**
     * 关闭（region 销毁/关停）：邮箱与重试队列中未结清消息
     * 全部 abort 并计数，不执行（目标 region 已不存在，
     * 执行即写已销毁状态）。幂等。
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        RegionMessage message;
        while ((message = mailbox.poll()) != null) {
            mailboxCount.decrementAndGet();
            if (message.abort()) {
                abortedOnClose.increment();
            }
        }
        synchronized (retryOutbox) {
            while ((message = retryOutbox.pollFirst()) != null) {
                if (message.abort()) {
                    abortedOnClose.increment();
                }
            }
            retryCount = 0;
        }
        synchronized (localQueue) {
            localQueue.clear();
            localCount = 0;
        }
        synchronized (seen) {
            seen.clear();
        }
    }

    public int mailboxSize() {
        return mailboxCount.get();
    }

    public int retrySize() {
        return retryCount;
    }

    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("region_id", regionId);
        stats.put("epoch", epoch);
        stats.put("closed", closed.get());
        stats.put("ticks_executed", ticksExecuted.sum());
        stats.put("lease_conflicts", leaseConflicts.sum());
        stats.put("mailbox_size", mailboxCount.get());
        stats.put("retry_size", retrySize());
        stats.put("prepared_accepted", preparedAccepted.sum());
        stats.put("prepared_duplicates", preparedDuplicates.sum());
        stats.put("prepared_backpressure", preparedBackpressure.sum());
        stats.put("prepared_rejected", preparedRejected.sum());
        stats.put("committed", committed.sum());
        stats.put("aborted_stale", abortedStale.sum());
        stats.put("aborted_failed", abortedFailed.sum());
        stats.put("aborted_on_close", abortedOnClose.sum());
        stats.put("retry_queued", retryQueued.sum());
        stats.put("retry_aborted", retryAborted.sum());
        stats.put("retry_rejected_full", retryRejectedFull.sum());
        stats.put("home_scheduler_id", homeSchedulerId);
        stats.put("assignment_epoch", assignmentEpoch);
        stats.put("tick_ema_nanos", tickEmaNanos);
        stats.put("stale_task_epoch", staleTaskEpoch.sum());
        stats.put("local_submitted", localSubmitted.sum());
        stats.put("local_executed", localExecuted.sum());
        stats.put("local_rejected", localRejected.sum());
        stats.put("overloaded", isOverloaded());
        stats.put("overload_ticks", overloadTicks.sum());
        stats.put("low_deferred", lowDeferred.sum());
        stats.put("overload_unbound_skipped", overloadUnboundSkipped.sum());
        stats.put("local_deadline_expired", localDeadlineExpired.sum());
        stats.put("commit_gate_held", commitGateHeld.sum());
        stats.put("commit_gate_forced", commitGateForced.sum());
        stats.put("stale_permits_rejected", stalePermitsRejected.sum());
        stats.put("exceptions_reported", exceptionsReported.sum());
        return stats;
    }
}
