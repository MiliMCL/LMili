package fun.bm.mili.lmili.thread.distributed;

import fun.bm.mili.config.modules.experiment.DistributedSchedulingConfig;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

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

    /** 显式装配（测试/诊断）：不读全局配置。 */
    public RegionDirectory(final int schedulerCount,
                           final int taskQueueCapacity,
                           final int stealMinDepth,
                           @NotNull final GlobalLoadCoordinator.Params params) {
        this.taskQueue = new DistributedTaskQueue(taskQueueCapacity);
        this.taskQueue.setDeadlinePolicy(
                DistributedSchedulingConfig.deadlineSchedulingEnabled,
                DistributedSchedulingConfig.getDeadlineUrgencyNanos());
        final List<AutonomousScheduler> autonomous = new ArrayList<>();
        for (int i = 0; i < Math.max(1, schedulerCount); i++) {
            autonomous.add(new AutonomousScheduler(i, taskQueue, stealMinDepth));
        }
        this.coordinator = new GlobalLoadCoordinator(autonomous, params);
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
        return getOrCreate(message.targetRegionId).offerPrepare(message);
    }

    /**
     * region tick 后记账：续分配租约，并机会式触发 C 层
     * 再平衡（间隔到才做，tick 路径不阻塞）。tick 载体
     * 同时按预算领取无绑定任务（B 层动态领取，含窃取）。
     */
    public void afterRegionTick(final long regionId) {
        coordinator.renewLease(regionId);
        if (DistributedSchedulingConfig.transferProtocolEnabled) {
            transfers.sweepTimeouts(regionId,
                    DistributedSchedulingConfig.getTransferTimeoutNanos());
        }
        int budget = taskQueue.isEmpty()
                ? 0 : DistributedSchedulingConfig.getUnboundClaimBudgetPerTick();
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
        for (final RegionLocalScheduler scheduler : schedulers.values()) {
            final Map<String, Object> s = scheduler.getStats();
            overloadTicks += ((Number) s.get("overload_ticks")).longValue();
            lowDeferred += ((Number) s.get("low_deferred")).longValue();
        }
        stats.put("distributed_overload_ticks", overloadTicks);
        stats.put("distributed_low_deferred", lowDeferred);
        stats.putAll(transfers.getStats());
        return stats;
    }
}
