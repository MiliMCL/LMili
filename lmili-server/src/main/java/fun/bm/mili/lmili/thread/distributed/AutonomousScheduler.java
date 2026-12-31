package fun.bm.mili.lmili.thread.distributed;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 自治调度器 —— 三层分布式协调调度的 A 层
 * （见 DISTRIBUTED-SCHEDULING.md §3）。
 *
 * <p>多个自治调度器并存，每个独立管理一部分 region
 * （{@link RegionLocalScheduler} 单元），本地决策：
 * region 的本地任务提交、tick 边界领取、无绑定任务的
 * 领取/窃取都由本调度器按本地状态决定，不等待全局
 * 协调。调度器之间通过协调机制交换负载信息
 * （{@link #publishLoad()} 发布、{@link #receivePeerLoads}
 * 接收 peer view），据此决定任务分配与窃取：</p>
 * <ul>
 *   <li><b>任务分配</b>：region 绑定任务进 B 层共享池并
 *       标记 home = 本调度器，只能由该 region 的 tick
 *       载体领取；无绑定任务标记 home 后任意 worker
 *       可领，home 决定公平轮转与窃取归属。</li>
 *   <li><b>窃取协议</b>：本调度器积压低且 peer view 显示
 *       某对端队列深度达到窃取阈值时，worker 领取时
 *       开启 allowSteal（B 层执行「自己无任务才窃取、
 *       自己有任务只窃取对端 HIGH」的纪律）。窃取只
 *       针对无绑定任务 —— region 绑定任务的所有权随
 *       region 分配走，不被窃取。</li>
 *   <li><b>region 归属</b>：由 C 层
 *       {@link GlobalLoadCoordinator} 分配/迁移；迁移时
 *       region 单元对象整体转移，邮箱/重试/epoch 保留，
 *       本调度器只更新归属表与 B 层接入的 home/epoch。</li>
 * </ul>
 *
 * <p>本类不创建线程：执行载体仍是既有 tick/slice 线程，
 * 它们以本调度器 id 为 home 从 B 层领取任务。</p>
 */
public final class AutonomousScheduler {

    public final int schedulerId;

    private final DistributedTaskQueue taskQueue;
    private final int stealMinDepth;
    /** 本调度器管理的 region 单元。 */
    private final ConcurrentHashMap<Long, RegionLocalScheduler> regions =
            new ConcurrentHashMap<>();
    /** 最近一次负载交换得到的 peer view（含自己）。 */
    private volatile Map<Integer, LoadSnapshot.SchedulerLoad> peerLoads = Map.of();

    private final LongAdder submittedRegionTasks = new LongAdder();
    private final LongAdder submittedUnboundTasks = new LongAdder();
    private final LongAdder submitRejected = new LongAdder();
    private final LongAdder unboundExecuted = new LongAdder();
    private final LongAdder unboundFailed = new LongAdder();
    private final LongAdder regionsGained = new LongAdder();
    private final LongAdder regionsLost = new LongAdder();

    /**
     * 健康熔断降级标记：纯 distributed 由 C 层按负载
     * 交换判定（§10.3）；hybrid 由顶层骨架按上递数据
     * 判定、目录写回（§13），供 C 层分配避开降级者。
     */
    private volatile boolean degraded;

    public boolean isDegraded() {
        return degraded;
    }

    void setDegraded(final boolean degraded) {
        this.degraded = degraded;
    }

    public AutonomousScheduler(final int schedulerId,
                               @NotNull final DistributedTaskQueue taskQueue,
                               final int stealMinDepth) {
        this.schedulerId = schedulerId;
        this.taskQueue = Objects.requireNonNull(taskQueue, "taskQueue");
        this.stealMinDepth = Math.max(1, stealMinDepth);
    }

    // ---- region 归属（C 层分配/迁移时调用）----

    /**
     * 接管一个 region 单元（初次分配或迁移迁入）。
     * 更新其 B 层接入的 home/epoch；邮箱等状态原样保留。
     */
    public void addRegion(@NotNull final RegionLocalScheduler region,
                          final long assignmentEpoch) {
        Objects.requireNonNull(region, "region");
        regions.put(region.regionId, region);
        region.attachTaskQueue(taskQueue, schedulerId, assignmentEpoch);
        regionsGained.increment();
    }

    /** 交出 region 归属（迁移迁出/销毁）。不关闭 region 单元。 */
    public RegionLocalScheduler removeRegion(final long regionId) {
        final RegionLocalScheduler removed = regions.remove(regionId);
        if (removed != null) {
            regionsLost.increment();
        }
        return removed;
    }

    public boolean ownsRegion(final long regionId) {
        return regions.containsKey(regionId);
    }

    public RegionLocalScheduler region(final long regionId) {
        return regions.get(regionId);
    }

    public int regionCount() {
        return regions.size();
    }

    public List<Long> regionIds() {
        return new ArrayList<>(regions.keySet());
    }

    List<RegionLocalScheduler> regionUnits() {
        return new ArrayList<>(regions.values());
    }

    // ---- 负载交换 ----

    /** 发布本调度器当前负载快照（A→C 与 A↔A 交换格式）。 */
    public LoadSnapshot.SchedulerLoad publishLoad() {
        final List<LoadSnapshot.RegionLoad> regionLoads = new ArrayList<>();
        long totalTickEma = 0;
        int mailbox = 0;
        int retry = 0;
        for (final RegionLocalScheduler region : regions.values()) {
            final LoadSnapshot.RegionLoad load = region.loadSnapshot();
            regionLoads.add(load);
            totalTickEma += load.tickEmaNanos();
            mailbox += load.mailboxSize();
            retry += load.retrySize();
        }
        return new LoadSnapshot.SchedulerLoad(schedulerId, regions.size(),
                totalTickEma, taskQueue.depthForHome(schedulerId),
                mailbox, retry, System.nanoTime(), regionLoads);
    }

    /** 接收协调机制广播的 peer view（窃取/分配决策依据）。 */
    public void receivePeerLoads(
            @NotNull final Map<Integer, LoadSnapshot.SchedulerLoad> loads) {
        peerLoads = Map.copyOf(Objects.requireNonNull(loads, "loads"));
    }

    public Map<Integer, LoadSnapshot.SchedulerLoad> peerLoads() {
        return peerLoads;
    }

    /**
     * 窃取决策（纯 distributed 本地决策，不问 C 层）：
     * 自己队列深度低于窃取阈值、且某对端深度达到阈值
     * 时开启窃取。hybrid 不走此路——窃取许可与阈值由
     * 骨架按上递数据下发（§13），领取时不扫 peer。
     */
    public boolean shouldSteal() {
        if (taskQueue.isEmpty()) {
            return false; // 空池无可窃，跳过 peer view 扫描
        }
        if (degraded) {
            return false; // 熔断降级：不领对端任务，先消化自己
        }
        if (taskQueue.depthForHome(schedulerId) >= stealMinDepth) {
            return false; // 自己已积压，先消化自己的
        }
        for (final LoadSnapshot.SchedulerLoad peer : peerLoads.values()) {
            if (peer.schedulerId() == schedulerId) {
                continue;
            }
            // 对端降级时窃取阈值减半，更积极分担其无绑定任务。
            final AutonomousScheduler peerScheduler = peerScheduler(peer.schedulerId());
            final int threshold = peerScheduler != null && peerScheduler.isDegraded()
                    ? Math.max(1, stealMinDepth / 2) : stealMinDepth;
            if (peer.queueDepth() >= threshold) {
                return true;
            }
        }
        return false;
    }

    /** peer 调度器引用（C 层装配时注入，供健康状态查询）。 */
    private volatile java.util.Map<Integer, AutonomousScheduler> peers = Map.of();

    void setPeers(@NotNull final java.util.Map<Integer, AutonomousScheduler> peers) {
        this.peers = Map.copyOf(peers);
    }

    private AutonomousScheduler peerScheduler(final int id) {
        return peers.get(id);
    }

    /** 有效窃取阈值：任一对端降级时减半（B 层领取纪律参数）。 */
    int effectiveStealMinDepth() {
        if (taskQueue.isEmpty()) {
            return stealMinDepth;
        }
        for (final AutonomousScheduler peer : peers.values()) {
            if (peer.schedulerId != schedulerId && peer.isDegraded()) {
                return Math.max(1, stealMinDepth / 2);
            }
        }
        return stealMinDepth;
    }

    // ---- 任务分配与领取 ----

    /**
     * 提交 region 绑定任务（只能由该 region tick 载体领取）。
     *
     * @return false = region 不归本调度器管，或池背压/关闭
     */
    public boolean submitRegionTask(final long regionId,
                                    @NotNull final DistributedTaskQueue.Priority priority,
                                    @NotNull final Runnable body) {
        return submitRegionTask(regionId, priority, 0L, body);
    }

    /** 提交带截止时间的 region 绑定任务（§10.2）。 */
    public boolean submitRegionTask(final long regionId,
                                    @NotNull final DistributedTaskQueue.Priority priority,
                                    final long deadlineNanos,
                                    @NotNull final Runnable body) {
        final RegionLocalScheduler region = regions.get(regionId);
        if (region == null) {
            submitRejected.increment();
            return false;
        }
        final DistributedTaskQueue.OfferResult result = taskQueue.offer(
                schedulerId, regionId, region.assignmentEpoch(), priority,
                deadlineNanos, body);
        if (result == DistributedTaskQueue.OfferResult.ACCEPTED) {
            submittedRegionTasks.increment();
            return true;
        }
        submitRejected.increment();
        return false;
    }

    /**
     * 提交无绑定任务（任意 worker 可领，home = 本调度器）。
     *
     * @return false = 池背压/关闭（显式拒绝，计数）
     */
    public boolean submitUnboundTask(@NotNull final DistributedTaskQueue.Priority priority,
                                     @NotNull final Runnable body) {
        return submitUnboundTask(priority, 0L, body);
    }

    /** 提交带截止时间的无绑定任务（§10.2）。 */
    public boolean submitUnboundTask(@NotNull final DistributedTaskQueue.Priority priority,
                                     final long deadlineNanos,
                                     @NotNull final Runnable body) {
        final DistributedTaskQueue.OfferResult result = taskQueue.offer(
                schedulerId, DistributedTaskQueue.UNBOUND_REGION, 0L, priority,
                deadlineNanos, body);
        if (result == DistributedTaskQueue.OfferResult.ACCEPTED) {
            submittedUnboundTasks.increment();
            return true;
        }
        submitRejected.increment();
        return false;
    }

    /**
     * worker 领取并执行无绑定任务（预算内，纯 distributed）。
     * 窃取开关由 {@link #shouldSteal()} 本地决策；
     * 自己无任务时 B 层允许窃取对端（allowSteal=true 时）。
     *
     * @return 实际执行条数
     */
    public int claimAndRunUnbound(@NotNull final String workerId, final int budget) {
        Objects.requireNonNull(workerId, "workerId");
        if (taskQueue.isEmpty()) {
            return 0; // 空池快路径：每 region 每 tick 调用
        }
        return claimAndRunUnbound(workerId, budget,
                shouldSteal(), effectiveStealMinDepth());
    }

    /**
     * worker 按骨架指令领取并执行无绑定任务（hybrid，§13）：
     * 窃取许可与有效阈值由顶层骨架帧许可下发，此处不再
     * 扫 peerLoads/peers 本地决策；B 层领取纪律（自己有
     * 任务只窃对端 HIGH 等）不变。
     *
     * @return 实际执行条数
     */
    public int claimAndRunUnbound(@NotNull final String workerId,
                                  final int budget,
                                  final boolean stealAllowed,
                                  final int stealMinDepth) {
        Objects.requireNonNull(workerId, "workerId");
        if (taskQueue.isEmpty()) {
            return 0; // 空池快路径：每 region 每 tick 调用
        }
        int executed = 0;
        int remaining = Math.max(0, budget);
        while (remaining-- > 0) {
            final DistributedTaskQueue.Claim claim = taskQueue.claimNext(
                    workerId, schedulerId, DistributedTaskQueue.UNBOUND_REGION,
                    true, stealAllowed, Math.max(1, stealMinDepth));
            if (claim == null) {
                break;
            }
            try {
                if (claim.execute()) {
                    executed++;
                    unboundExecuted.increment();
                }
            } catch (Throwable t) {
                unboundFailed.increment();
                // 单条失败不阻断 worker；异常已在任务状态结清。
            }
        }
        return executed;
    }

    public Map<String, Object> getStats() {
        final LoadSnapshot.SchedulerLoad load = publishLoad();
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("scheduler_id", schedulerId);
        stats.put("regions", load.regionCount());
        stats.put("load_score", Math.round(load.score()));
        stats.put("queue_depth", load.queueDepth());
        stats.put("mailbox_backlog", load.mailboxBacklog());
        stats.put("retry_backlog", load.retryBacklog());
        stats.put("submitted_region_tasks", submittedRegionTasks.sum());
        stats.put("submitted_unbound_tasks", submittedUnboundTasks.sum());
        stats.put("submit_rejected", submitRejected.sum());
        stats.put("unbound_executed", unboundExecuted.sum());
        stats.put("unbound_failed", unboundFailed.sum());
        stats.put("regions_gained", regionsGained.sum());
        stats.put("regions_lost", regionsLost.sum());
        stats.put("should_steal", shouldSteal());
        stats.put("degraded", degraded);
        return stats;
    }
}
