package fun.bm.mili.lmili.thread.distributed;

import fun.bm.mili.config.modules.experiment.DistributedSchedulingConfig;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Region 目录 —— 三层分布式协调调度的装配与路由入口
 * （见 DISTRIBUTED-SCHEDULING.md §3）。
 *
 * <p>三层装配在此完成：</p>
 * <ul>
 *   <li><b>C 层</b> {@link GlobalLoadCoordinator}：全局负载
 *       协调，region 分配/再平衡/迁移，不执行 tick。</li>
 *   <li><b>A 层</b> {@link AutonomousScheduler} × N：每个
 *       独立管理一部分 region，经协调机制交换负载、
 *       分配/窃取任务。</li>
 *   <li><b>B 层</b> {@link DistributedTaskQueue}：共享任务池，
 *       tick/slice 载体动态领取。</li>
 *   <li><b>region 单元</b> {@link RegionLocalScheduler}：
 *       本地 phase 顺序、邮箱两阶段、epoch/租约。</li>
 * </ul>
 *
 * <p>目录本身仍只做路由查找与装配：regionId → region 单元
 * 注册表、prepare 投递到目标邮箱。目标 region 尚无单元时
 * 按需创建并经 C 层分配给自治调度器（消息先入邮箱，
 * 目标首次 tick 时 commit）；region 销毁时摘除分配并
 * 关闭单元，未结清消息 abort 计数。同 id 重建得到全新
 * 单元（epoch 从 0 起），旧消息不会串到新 region。</p>
 */
public final class RegionDirectory {

    private final ConcurrentHashMap<Long, RegionLocalScheduler> schedulers =
            new ConcurrentHashMap<>();
    private final DistributedTaskQueue taskQueue;
    private final GlobalLoadCoordinator coordinator;
    private final CrossRegionTransfer transfers = new CrossRegionTransfer(this);
    /**
     * 统一调度顶层骨架（hybrid 模式上层，§12）：全局帧/
     * phase 序/预算/一致性水位。纯 distributed 模式下
     * 不发许可（仅帧打戳与统计），不参与 tick 路径。
     */
    private final UnifiedFrameSkeleton skeleton;
    /** 已应用的骨架计划代号（防同一计划再平衡指令被多线程重复应用）。 */
    private final AtomicLong lastAppliedPlanGeneration = new AtomicLong();
    /** 创建/销毁互斥（只护装配，不护 tick 热路径查找）。 */
    private final Object lifecycleLock = new Object();

    /** 生产装配：参数取当前配置。 */
    public RegionDirectory() {
        this(DistributedSchedulingConfig.getSchedulerCount(),
                DistributedSchedulingConfig.getTaskQueueCapacity(),
                DistributedSchedulingConfig.getStealMinDepth(),
                new GlobalLoadCoordinator.Params(
                        DistributedSchedulingConfig.getRebalanceIntervalMs() * 1_000_000L,
                        DistributedSchedulingConfig.getImbalanceThreshold(),
                        DistributedSchedulingConfig.getMaxMigrationsPerRound(),
                        DistributedSchedulingConfig.getMigrationCooldownMs() * 1_000_000L,
                        DistributedSchedulingConfig.getAssignmentLeaseMs() * 1_000_000L,
                        DistributedSchedulingConfig.healthCheckEnabled,
                        DistributedSchedulingConfig.getDegradedThreshold(),
                        DistributedSchedulingConfig.getDegradedRounds()));
    }

    /** 显式装配（测试/诊断）：骨架参数取配置。 */
    public RegionDirectory(final int schedulerCount,
                           final int taskQueueCapacity,
                           final int stealMinDepth,
                           @NotNull final GlobalLoadCoordinator.Params params) {
        this(schedulerCount, taskQueueCapacity, stealMinDepth, params,
                new UnifiedFrameSkeleton.Params(
                        50_000_000L,
                        DistributedSchedulingConfig.getFrameMaxSkewFrames(),
                        DistributedSchedulingConfig.getFramePlanIntervalNanos(),
                        DistributedSchedulingConfig.getFrameActiveWindowNanos(),
                        DistributedSchedulingConfig.getDrainBudgetPerTick(),
                        DistributedSchedulingConfig.getUnboundClaimBudgetPerTick(),
                        DistributedSchedulingConfig.getCommitGateForceAgeEpochs(),
                        // §13：过载/降级/窃取/再平衡阈值上递骨架，
                        // 与纯 distributed 本地/C 层判定同源配置。
                        DistributedSchedulingConfig.getTickBudgetNanos(),
                        DistributedSchedulingConfig.overloadProtectionEnabled,
                        DistributedSchedulingConfig.getOverloadDrainPercent(),
                        DistributedSchedulingConfig.getImbalanceThreshold(),
                        DistributedSchedulingConfig.getDegradedThreshold(),
                        DistributedSchedulingConfig.getDegradedRounds(),
                        DistributedSchedulingConfig.getStealMinDepth(),
                        DistributedSchedulingConfig.healthCheckEnabled,
                        // §14 预防参数（合并/序号/震荡/异常通道）
                        DistributedSchedulingConfig.getReportMergeWindowNanos(),
                        DistributedSchedulingConfig.getBackpressureSurgeThreshold(),
                        DistributedSchedulingConfig.getPolicyCooldownNanos(),
                        DistributedSchedulingConfig.getPolicyHysteresisRatio(),
                        DistributedSchedulingConfig.getExceptionThreshold(),
                        DistributedSchedulingConfig.getExceptionWindowNanos(),
                        DistributedSchedulingConfig.getExceptionIsolationNanos()));
    }

    /** 全显式装配（测试注入骨架参数/假时钟骨架时用）。 */
    public RegionDirectory(final int schedulerCount,
                           final int taskQueueCapacity,
                           final int stealMinDepth,
                           @NotNull final GlobalLoadCoordinator.Params params,
                           @NotNull final UnifiedFrameSkeleton.Params skeletonParams) {
        this(schedulerCount, taskQueueCapacity, stealMinDepth, params,
                new UnifiedFrameSkeleton(skeletonParams));
    }

    /** 全显式装配（测试注入骨架实例）。 */
    public RegionDirectory(final int schedulerCount,
                           final int taskQueueCapacity,
                           final int stealMinDepth,
                           @NotNull final GlobalLoadCoordinator.Params params,
                           @NotNull final UnifiedFrameSkeleton skeleton) {
        this.taskQueue = new DistributedTaskQueue(taskQueueCapacity);
        this.taskQueue.setDeadlinePolicy(
                DistributedSchedulingConfig.deadlineSchedulingEnabled,
                DistributedSchedulingConfig.getDeadlineUrgencyNanos());
        final List<AutonomousScheduler> autonomous = new ArrayList<>();
        for (int i = 0; i < Math.max(1, schedulerCount); i++) {
            autonomous.add(new AutonomousScheduler(i, taskQueue, stealMinDepth));
        }
        this.coordinator = new GlobalLoadCoordinator(autonomous, params);
        this.skeleton = Objects.requireNonNull(skeleton, "skeleton");
    }

    /** 统一调度顶层骨架（hybrid 上层）。 */
    public UnifiedFrameSkeleton skeleton() {
        return skeleton;
    }

    /** C 层全局负载协调器。 */
    public GlobalLoadCoordinator coordinator() {
        return coordinator;
    }

    /** B 层分布式任务队列。 */
    public DistributedTaskQueue taskQueue() {
        return taskQueue;
    }

    /** A 层自治调度器列表。 */
    public List<AutonomousScheduler> autonomousSchedulers() {
        return coordinator.schedulers();
    }

    /** region 当前归属的自治调度器；未分配返回 null。 */
    public AutonomousScheduler autonomousSchedulerOf(final long regionId) {
        final GlobalLoadCoordinator.Assignment assignment =
                coordinator.assignmentOf(regionId);
        return assignment == null ? null : coordinator.scheduler(assignment.schedulerId());
    }

    /**
     * 取得或创建某 region 的本地调度器单元。
     * 新建单元经 C 层分配给负载最低的自治调度器，
     * 并接入 B 层任务队列（home/epoch 随分配）。
     */
    public RegionLocalScheduler getOrCreate(final long regionId) {
        final RegionLocalScheduler existing = schedulers.get(regionId);
        if (existing != null) {
            return existing;
        }
        synchronized (lifecycleLock) {
            final RegionLocalScheduler raced = schedulers.get(regionId);
            if (raced != null) {
                return raced;
            }
            final RegionLocalScheduler created = new RegionLocalScheduler(
                    regionId,
                    DistributedSchedulingConfig.getMailboxCapacity(),
                    DistributedSchedulingConfig.getRetryCapacity(),
                    DistributedSchedulingConfig.getDrainBudgetPerTick(),
                    DistributedSchedulingConfig.getMaxMessageAgeEpochs(),
                    DistributedSchedulingConfig.getMaxRetryAttempts());
            // §14.5 异常独立通道：单元异常直达骨架，不合并
            created.setExceptionReporter(
                    kind -> skeleton.reportException(regionId, kind));
            created.configureOverload(
                    DistributedSchedulingConfig.overloadProtectionEnabled,
                    DistributedSchedulingConfig.getTickBudgetNanos(),
                    DistributedSchedulingConfig.getOverloadDrainPercent());
            schedulers.put(regionId, created);
            coordinator.assignRegion(created);
            return created;
        }
    }

    /** 仅查找，不创建（诊断/测试用）。 */
    public RegionLocalScheduler get(final long regionId) {
        return schedulers.get(regionId);
    }

    /**
     * 路由一条 prepare 到目标 region 邮箱。
     * 目标单元不存在时创建并分配（见类注释）；已关闭则 REJECTED。
     */
    public RegionMessage.PrepareResult routePrepare(@NotNull final RegionMessage message) {
        Objects.requireNonNull(message, "message");
        // hybrid 一致性：打源帧戳（只打第一次），目标
        // commit 时与骨架水位比较。纯 distributed 下
        // 无许可、门不生效，打戳无害且便于模式切换对账。
        message.stampSourceFrame(skeleton.currentFrame());
        return getOrCreate(message.targetRegionId).offerPrepare(message);
    }

    /**
     * hybrid 模式 region tick 入口（§13 分工）：骨架用
     * 上一报告发帧许可（帧号/phase 序/最终预算/窃取与
     * 降级指令/水位，begin 不上递）→ region 单元在许可
     * 约束内自治推进 → tick 结束上递一次必要原始量
     * （推进 frontier、机会式重算计划）→ 按许可预算与
     * 窃取指令领取无绑定任务 → 计划重算时应用骨架指令
     * （降级写回 A 层、再平衡经 C 层执行）。phase 本体
     * 抛异常时仍上递帧完成（frontier 不因单 region
     * 异常停滞），异常原样向上抛。
     */
    public void executeHybridTick(final long regionId,
                                  @NotNull final Runnable chunkPhase,
                                  @NotNull final Runnable entityPhase,
                                  @NotNull final Runnable blockEntityPhase) {
        final RegionLocalScheduler unit = getOrCreate(regionId);
        final UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(regionId);
        boolean completed = false;
        boolean planRecomputed = false;
        try {
            unit.executeTickPhases(chunkPhase, entityPhase,
                    blockEntityPhase, this, permit);
            completed = true;
        } catch (Throwable t) {
            // §14.5 phase 异常走独立通道立即上递骨架
            // （不被报告合并吞掉），原样向上抛。
            skeleton.reportException(regionId,
                    UnifiedFrameSkeleton.ExceptionKind.PHASE);
            throw t;
        } finally {
            planRecomputed = skeleton.endFrame(
                    permit, unit.coordinationSnapshot());
        }
        if (completed) {
            afterHybridTick(regionId, permit, planRecomputed);
        } else if (planRecomputed) {
            applySkeletonDirectives();
        }
    }

    /**
     * hybrid tick 后记账：续租、转移清扫、按许可最终
     * 预算与窃取指令领取无绑定任务（过载已含在许可
     * 预算中，不再本地判过载暂停；窃取不扫 peer），
     * 计划重算时应用骨架指令。不再调 C 层
     * maybeRebalance——再平衡决策已上递骨架计划。
     * 先领取后应用指令：许可指令对应 tick 时的 home，
     * 再平衡迁移不应改变本帧领取归属。
     */
    private void afterHybridTick(final long regionId,
                                 @NotNull final UnifiedFrameSkeleton.FramePermit permit,
                                 final boolean planRecomputed) {
        coordinator.renewLease(regionId);
        if (DistributedSchedulingConfig.transferProtocolEnabled) {
            transfers.sweepTimeouts(regionId,
                    DistributedSchedulingConfig.getTransferTimeoutNanos());
        }
        final int budget = taskQueue.isEmpty() ? 0 : permit.unboundClaimBudget;
        if (budget > 0) {
            final AutonomousScheduler home = autonomousSchedulerOf(regionId);
            if (home != null) {
                home.claimAndRunUnbound(Thread.currentThread().getName(),
                        budget, permit.stealAllowed, permit.stealMinDepth);
            }
        }
        if (planRecomputed) {
            applySkeletonDirectives();
        }
    }

    /**
     * 应用骨架计划指令到其他组件（统一依照上递数据
     * 调整组件，§13）：降级状态写回各自治调度器（供
     * C 层 leastLoaded 分配避开降级者；计划未覆盖的
     * 调度器按未降级清掉陈旧标记），再平衡指令经
     * C 层 migrateBest 执行一个候选（不做负载广播/
     * 健康判定）。同一计划代号只应用一次，防多 tick
     * 线程重复迁移；被更新计划取代的旧代号直接跳过。
     */
    private void applySkeletonDirectives() {
        final UnifiedFrameSkeleton.BudgetPlan current = skeleton.currentPlan();
        long applied = lastAppliedPlanGeneration.get();
        while (current.generation() > applied) {
            if (lastAppliedPlanGeneration.compareAndSet(
                    applied, current.generation())) {
                for (final AutonomousScheduler scheduler
                        : coordinator.schedulers()) {
                    final UnifiedFrameSkeleton.SchedulerDirective directive =
                            current.schedulerDirectives().get(scheduler.schedulerId);
                    scheduler.setDegraded(
                            directive != null && directive.degraded());
                }
                if (current.rebalanceSourceSchedulerId() >= 0
                        && current.rebalanceTargetSchedulerId() >= 0) {
                    coordinator.migrateBest(
                            current.rebalanceSourceSchedulerId(),
                            current.rebalanceTargetSchedulerId(),
                            System.nanoTime());
                }
                return;
            }
            applied = lastAppliedPlanGeneration.get();
        }
    }

    /**
     * 纯 distributed region tick 后记账（无许可，行为
     * 不变）：续分配租约，并机会式触发 C 层再平衡
     * （间隔到才做，tick 路径不阻塞）。tick 载体同时
     * 按配置预算领取无绑定任务（B 层动态领取，含本地
     * 窃取决策），本地过载时暂停领取。
     */
    public void afterRegionTick(final long regionId) {
        coordinator.renewLease(regionId);
        if (DistributedSchedulingConfig.transferProtocolEnabled) {
            transfers.sweepTimeouts(regionId,
                    DistributedSchedulingConfig.getTransferTimeoutNanos());
        }
        int budget = taskQueue.isEmpty() ? 0
                : DistributedSchedulingConfig.getUnboundClaimBudgetPerTick();
        final RegionLocalScheduler unit = budget > 0 ? schedulers.get(regionId) : null;
        if (budget > 0 && unit != null && unit.isOverloaded()) {
            // 过载降级：暂停无绑定领取，tick 预算留给 phase 本体。
            unit.noteOverloadUnboundSkipped();
            budget = 0;
        }
        if (budget > 0) {
            final AutonomousScheduler home = autonomousSchedulerOf(regionId);
            if (home != null) {
                home.claimAndRunUnbound(Thread.currentThread().getName(), budget);
            }
        }
        coordinator.maybeRebalance();
    }

    /**
     * 跨 region 转移协议入口（§10.4）：目标 accept →
     * 源 release 两阶段，超时 abort/UNKNOWN 语义见
     * {@link CrossRegionTransfer}。功能关闭时返回 -1
     * 且不投递任何消息（调用方走旧路径）。
     */
    public long beginTransfer(final long sourceRegionId,
                              final long targetRegionId,
                              final String label,
                              @NotNull final Runnable targetAccept,
                              @NotNull final Runnable sourceRelease,
                              @NotNull final Runnable onAbort) {
        if (!DistributedSchedulingConfig.transferProtocolEnabled) {
            return -1L;
        }
        return transfers.begin(sourceRegionId, targetRegionId, label,
                targetAccept, sourceRelease, onAbort);
    }

    public CrossRegionTransfer transfers() {
        return transfers;
    }

    /** 立即做一轮负载交换 + 再平衡（诊断/测试用）。 */
    public int rebalanceNow() {
        return coordinator.rebalance(System.nanoTime());
    }

    /** region 销毁：摘除分配并关闭其本地调度器。幂等。 */
    public void remove(final long regionId) {
        synchronized (lifecycleLock) {
            final RegionLocalScheduler scheduler = schedulers.remove(regionId);
            coordinator.unassignRegion(regionId);
            skeleton.forgetRegion(regionId);
            if (scheduler != null) {
                scheduler.close();
            }
        }
    }

    /** 关停：关闭全部 region 单元与 B 层队列并清空目录。 */
    public void closeAll() {
        synchronized (lifecycleLock) {
            for (final RegionLocalScheduler scheduler : schedulers.values()) {
                scheduler.close();
            }
            schedulers.clear();
            for (final Long regionId
                    : new ArrayList<>(coordinatorAssignmentsSnapshot())) {
                coordinator.unassignRegion(regionId);
            }
            taskQueue.close();
            skeleton.clear();
        }
    }

    private List<Long> coordinatorAssignmentsSnapshot() {
        final List<Long> ids = new ArrayList<>();
        for (final AutonomousScheduler scheduler : coordinator.schedulers()) {
            ids.addAll(scheduler.regionIds());
        }
        return ids;
    }

    public int size() {
        return schedulers.size();
    }

    /** 聚合统计（/miperf 出口）：三层 + region 单元计数求和。 */
    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("scheduling_mode", DistributedSchedulingConfig.mode().name().toLowerCase(
                java.util.Locale.ROOT));
        stats.put("distributed_regions", schedulers.size());
        // C/A 层：协调器与各自治调度器负载/迁移/窃取计数
        stats.putAll(coordinator.getStats());
        // B 层：任务池深度/领取/窃取/背压计数
        stats.putAll(taskQueue.getStats());
        long mailbox = 0, retry = 0, committed = 0, backpressure = 0,
                stale = 0, failed = 0, duplicates = 0, leaseConflicts = 0;
        for (final RegionLocalScheduler scheduler : schedulers.values()) {
            final Map<String, Object> s = scheduler.getStats();
            mailbox += ((Number) s.get("mailbox_size")).longValue();
            retry += ((Number) s.get("retry_size")).longValue();
            committed += ((Number) s.get("committed")).longValue();
            backpressure += ((Number) s.get("prepared_backpressure")).longValue();
            stale += ((Number) s.get("aborted_stale")).longValue();
            failed += ((Number) s.get("aborted_failed")).longValue();
            duplicates += ((Number) s.get("prepared_duplicates")).longValue();
            leaseConflicts += ((Number) s.get("lease_conflicts")).longValue();
        }
        stats.put("distributed_mailbox_size", mailbox);
        stats.put("distributed_retry_size", retry);
        stats.put("distributed_committed", committed);
        stats.put("distributed_backpressure", backpressure);
        stats.put("distributed_aborted_stale", stale);
        stats.put("distributed_aborted_failed", failed);
        stats.put("distributed_duplicates", duplicates);
        stats.put("distributed_lease_conflicts", leaseConflicts);
        long overloadTicks = 0, lowDeferred = 0;
        long gateHeld = 0, gateForced = 0;
        long stalePermitsRejected = 0, exceptionsReported = 0;
        for (final RegionLocalScheduler scheduler : schedulers.values()) {
            final Map<String, Object> s = scheduler.getStats();
            overloadTicks += ((Number) s.get("overload_ticks")).longValue();
            lowDeferred += ((Number) s.get("low_deferred")).longValue();
            gateHeld += ((Number) s.get("commit_gate_held")).longValue();
            gateForced += ((Number) s.get("commit_gate_forced")).longValue();
            stalePermitsRejected +=
                    ((Number) s.get("stale_permits_rejected")).longValue();
            exceptionsReported +=
                    ((Number) s.get("exceptions_reported")).longValue();
        }
        stats.put("distributed_stale_permits_rejected", stalePermitsRejected);
        stats.put("distributed_exceptions_reported", exceptionsReported);
        stats.put("distributed_overload_ticks", overloadTicks);
        stats.put("distributed_low_deferred", lowDeferred);
        stats.put("distributed_commit_gate_held", gateHeld);
        stats.put("distributed_commit_gate_forced", gateForced);
        // hybrid 顶层骨架：帧/frontier/水位/预算计划/phase 计量
        stats.putAll(skeleton.getStats());
        stats.putAll(transfers.getStats());
        return stats;
    }
}
