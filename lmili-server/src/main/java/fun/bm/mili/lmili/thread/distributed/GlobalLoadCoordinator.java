package fun.bm.mili.lmili.thread.distributed;

import com.mojang.logging.LogUtils;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 全局负载协调器 —— 三层分布式协调调度的 C 层
 * （见 DISTRIBUTED-SCHEDULING.md §3）。
 *
 * <p>上层只做全局负载协调，不直接执行 tick、不决定
 * phase 顺序、不领取任务：</p>
 * <ul>
 *   <li><b>周期收集负载</b>：{@link #exchangeLoads()} 收集
 *       各自治调度器（A 层）的 {@link LoadSnapshot.SchedulerLoad}
 *       并广播 peer view（A↔A 负载交换经此协调机制完成，
 *       调度器之间不直接互连）。</li>
 *   <li><b>region 分配</b>：新 region 分配给当前负载分
 *       最低的自治调度器（无快照时按 region 数），
 *       分配带 epoch 与租约。</li>
 *   <li><b>再平衡</b>：{@link #rebalance(long)} 在负载
 *       不均超过阈值时把 region 从最忙调度器迁往最闲
 *       调度器（每轮限量、每 region 冷却、防抖动）。
 *       迁移带 epoch/租约保护：epoch 递增使 B 层旧
 *       epoch 任务在领取时重入队，region 单元对象
 *       整体转移使邮箱/重试消息不丢。</li>
 *   <li><b>租约</b>：分配租约由 region tick 续租
 *       （{@link #renewLease(long)}）；过期只影响
 *       再平衡资格判定与诊断，不杀 region、不中断 tick
 *       —— 世界状态安全优先于协调新鲜度。</li>
 * </ul>
 *
 * <p>触发方式：无自建线程。纯 distributed 下 tick 路径
 * 机会式调用 {@link #maybeRebalance()}（间隔到且 CAS
 * 抢到执行权的 tick 线程做一轮，其余跳过），或测试/
 * 诊断直接调用 {@link #rebalance(long)}。hybrid 下
 * 健康/再平衡决策上递顶层骨架（§13），本类只保留
 * 分配/租约与按指令迁移执行（{@link #migrateBest}），
 * 不再周期广播 peer view 与骨架计划并行。</p>
 */
public final class GlobalLoadCoordinator {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** region 分配状态。 */
    public enum AssignmentState {
        ACTIVE,
        /** 迁移中（epoch 已递增、归属切换未完成标记）。 */
        MIGRATING
    }

    /** region → 自治调度器分配记录（epoch/租约保护）。 */
    public record Assignment(long regionId, int schedulerId, long epoch,
                             long leaseExpiryNanos, AssignmentState state) {
    }

    /** 再平衡参数（配置注入，测试可直构造）。 */
    public record Params(long rebalanceIntervalNanos,
                         double imbalanceThreshold,
                         int maxMigrationsPerRound,
                         long migrationCooldownNanos,
                         long assignmentLeaseNanos,
                         boolean healthCheckEnabled,
                         double degradedThreshold,
                         int degradedRounds) {
        public Params {
            rebalanceIntervalNanos = Math.max(1_000_000L, rebalanceIntervalNanos);
            imbalanceThreshold = Math.max(0.05, imbalanceThreshold);
            maxMigrationsPerRound = Math.max(1, maxMigrationsPerRound);
            migrationCooldownNanos = Math.max(0L, migrationCooldownNanos);
            assignmentLeaseNanos = Math.max(1_000_000L, assignmentLeaseNanos);
            degradedThreshold = Math.max(0.05, degradedThreshold);
            degradedRounds = Math.max(1, degradedRounds);
        }

        /** 兼容旧构造：健康熔断默认开启（阈值 50%、连续 3 轮）。 */
        public Params(final long rebalanceIntervalNanos,
                      final double imbalanceThreshold,
                      final int maxMigrationsPerRound,
                      final long migrationCooldownNanos,
                      final long assignmentLeaseNanos) {
            this(rebalanceIntervalNanos, imbalanceThreshold,
                    maxMigrationsPerRound, migrationCooldownNanos,
                    assignmentLeaseNanos, true, 0.5, 3);
        }
    }

    private final List<AutonomousScheduler> schedulers;
    private final Params params;
    private final ConcurrentHashMap<Long, Assignment> assignments =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> lastMigrationNanos =
            new ConcurrentHashMap<>();
    /** 分配/迁移互斥（只护归属切换，不护 tick 路径）。 */
    private final Object assignmentLock = new Object();
    private volatile Map<Integer, LoadSnapshot.SchedulerLoad> lastLoads = Map.of();
    private volatile long lastRebalanceNanos;
    private final java.util.concurrent.atomic.AtomicBoolean rebalancing =
            new java.util.concurrent.atomic.AtomicBoolean();

    private final LongAdder assigned = new LongAdder();
    private final LongAdder migrations = new LongAdder();
    private final LongAdder rebalanceRounds = new LongAdder();
    private final LongAdder leaseRenewals = new LongAdder();
    private final LongAdder leaseExpiredSeen = new LongAdder();
    private final LongAdder degradedTransitions = new LongAdder();
    private final LongAdder recoveredTransitions = new LongAdder();
    /** 健康熔断：连续超载轮数（schedulerId → 轮数）。 */
    private final ConcurrentHashMap<Integer, Integer> overloadRounds =
            new ConcurrentHashMap<>();

    public GlobalLoadCoordinator(@NotNull final List<AutonomousScheduler> schedulers,
                                 @NotNull final Params params) {
        Objects.requireNonNull(schedulers, "schedulers");
        if (schedulers.isEmpty()) {
            throw new IllegalArgumentException("at least one autonomous scheduler");
        }
        this.schedulers = List.copyOf(schedulers);
        this.params = Objects.requireNonNull(params, "params");
        final Map<Integer, AutonomousScheduler> byId = new HashMap<>();
        for (final AutonomousScheduler scheduler : this.schedulers) {
            byId.put(scheduler.schedulerId, scheduler);
        }
        for (final AutonomousScheduler scheduler : this.schedulers) {
            scheduler.setPeers(byId);
        }
        // 首次 tick 即可触发一轮负载交换（nanoTime 原点任意，
        // 不能假设 lastRebalanceNanos=0 已过期）。
        this.lastRebalanceNanos =
                System.nanoTime() - params.rebalanceIntervalNanos();
    }

    public List<AutonomousScheduler> schedulers() {
        return schedulers;
    }

    public AutonomousScheduler scheduler(final int schedulerId) {
        for (final AutonomousScheduler scheduler : schedulers) {
            if (scheduler.schedulerId == schedulerId) {
                return scheduler;
            }
        }
        return null;
    }

    public Assignment assignmentOf(final long regionId) {
        return assignments.get(regionId);
    }

    // ---- 分配 ----

    /**
     * 把 region 单元分配给负载最低的自治调度器。
     * 已分配时返回现有分配（幂等，不重复迁移）。
     */
    public Assignment assignRegion(@NotNull final RegionLocalScheduler region) {
        Objects.requireNonNull(region, "region");
        synchronized (assignmentLock) {
            final Assignment existing = assignments.get(region.regionId);
            if (existing != null) {
                return existing;
            }
            final AutonomousScheduler target = leastLoaded();
            final Assignment assignment = new Assignment(region.regionId,
                    target.schedulerId, 1L,
                    System.nanoTime() + params.assignmentLeaseNanos(),
                    AssignmentState.ACTIVE);
            assignments.put(region.regionId, assignment);
            target.addRegion(region, assignment.epoch());
            assigned.increment();
            return assignment;
        }
    }

    /** 摘除分配（region 销毁时；region 单元关闭由目录负责）。 */
    public Assignment unassignRegion(final long regionId) {
        synchronized (assignmentLock) {
            final Assignment removed = assignments.remove(regionId);
            if (removed != null) {
                final AutonomousScheduler owner = scheduler(removed.schedulerId());
                if (owner != null) {
                    owner.removeRegion(regionId);
                }
            }
            lastMigrationNanos.remove(regionId);
            return removed;
        }
    }

    /**
     * region tick 续租（tick 路径调用）。节流：剩余租期过半
     * 时直接跳过 —— 原实现每 region 每 tick computeIfPresent
     * 并新分配一个 Assignment（压测 50 region × ~12 TPS =
     * 600 次/秒 CHM 写 + 分配），租期 30s 下绝大多数是无谓
     * 刷新。跳过不改变过期语义：真正续租仍在过期前半程
     * 完成，迁移判定读到的过期时刻至多差半个租期且只会
     * 更早，不会把已过期租约误判为有效。
     */
    public void renewLease(final long regionId) {
        final Assignment current = assignments.get(regionId);
        if (current == null) {
            return;
        }
        final long now = System.nanoTime();
        if (current.leaseExpiryNanos() - now
                > params.assignmentLeaseNanos() / 2) {
            return;
        }
        assignments.computeIfPresent(regionId, (id, assignment) -> {
            leaseRenewals.increment();
            return new Assignment(id, assignment.schedulerId(), assignment.epoch(),
                    now + params.assignmentLeaseNanos(),
                    assignment.state());
        });
    }

    private AutonomousScheduler leastLoaded() {
        AutonomousScheduler best = null;
        double bestScore = Double.MAX_VALUE;
        // 健康熔断：有非降级调度器时不向降级者分配新 region。
        final boolean anyHealthy = schedulers.stream()
                .anyMatch(scheduler -> !scheduler.isDegraded());
        for (final AutonomousScheduler scheduler : schedulers) {
            if (anyHealthy && scheduler.isDegraded()) {
                continue;
            }
            final LoadSnapshot.SchedulerLoad load = lastLoads.get(scheduler.schedulerId);
            // 无快照时以 region 数为代理负载；有快照用统一负载分，
            // 并叠加 region 数小权重防空调度器被瞬间灌满。
            final double score = load == null
                    ? scheduler.regionCount() * 1_000_000.0
                    : load.score() + scheduler.regionCount() * 1_000.0;
            if (score < bestScore) {
                bestScore = score;
                best = scheduler;
            }
        }
        return best;
    }

    // ---- 负载交换 ----

    /**
     * 收集各自治调度器负载并广播 peer view。
     *
     * @return 本轮快照（schedulerId → 负载）
     */
    public Map<Integer, LoadSnapshot.SchedulerLoad> exchangeLoads() {
        final Map<Integer, LoadSnapshot.SchedulerLoad> loads = new HashMap<>();
        for (final AutonomousScheduler scheduler : schedulers) {
            loads.put(scheduler.schedulerId, scheduler.publishLoad());
        }
        final Map<Integer, LoadSnapshot.SchedulerLoad> view = Map.copyOf(loads);
        lastLoads = view;
        updateHealth(view);
        for (final AutonomousScheduler scheduler : schedulers) {
            scheduler.receivePeerLoads(view);
        }
        return view;
    }

    /**
     * 健康熔断判定（§10.3）：负载分持续超均值阈值达
     * degradedRounds 轮 → 降级（停分配、优先迁出、
     * 对端积极窃取）；回落到均值 (1+阈值/2) 内恢复
     * （迟滞防抖）。单调度器/零负载时不判定。
     */
    private void updateHealth(
            final Map<Integer, LoadSnapshot.SchedulerLoad> loads) {
        if (!params.healthCheckEnabled() || loads.size() < 2) {
            return;
        }
        double total = 0;
        for (final LoadSnapshot.SchedulerLoad load : loads.values()) {
            total += load.score();
        }
        final double average = total / loads.size();
        if (average <= 0) {
            return;
        }
        for (final AutonomousScheduler scheduler : schedulers) {
            final LoadSnapshot.SchedulerLoad load = loads.get(scheduler.schedulerId);
            if (load == null) {
                continue;
            }
            if (load.score() > average * (1.0 + params.degradedThreshold())) {
                final int rounds = overloadRounds.merge(
                        scheduler.schedulerId, 1, Integer::sum);
                if (rounds >= params.degradedRounds() && !scheduler.isDegraded()) {
                    scheduler.setDegraded(true);
                    degradedTransitions.increment();
                    LOGGER.warn("[DistributedScheduling] Scheduler #{} degraded "
                                    + "(score {} vs avg {}, {} rounds)",
                            scheduler.schedulerId, Math.round(load.score()),
                            Math.round(average), rounds);
                }
            } else if (load.score()
                    <= average * (1.0 + params.degradedThreshold() / 2.0)) {
                overloadRounds.remove(scheduler.schedulerId);
                if (scheduler.isDegraded()) {
                    scheduler.setDegraded(false);
                    recoveredTransitions.increment();
                    LOGGER.info("[DistributedScheduling] Scheduler #{} recovered",
                            scheduler.schedulerId);
                }
            }
        }
    }

    public Map<Integer, LoadSnapshot.SchedulerLoad> lastLoads() {
        return lastLoads;
    }

    // ---- 再平衡与迁移 ----

    /**
     * 机会式再平衡（tick 路径调用）：间隔未到或已有
     * 线程在做再平衡时直接跳过，不阻塞 tick。
     *
     * @return 本轮迁移数（跳过时 0）
     */
    public int maybeRebalance() {
        final long now = System.nanoTime();
        if (now - lastRebalanceNanos < params.rebalanceIntervalNanos()) {
            return 0;
        }
        if (!rebalancing.compareAndSet(false, true)) {
            return 0;
        }
        try {
            lastRebalanceNanos = now;
            return rebalance(now);
        } finally {
            rebalancing.set(false);
        }
    }

    /**
     * 一轮再平衡：交换负载 → 若最忙/最闲负载分差超过
     * 阈值，把最忙调度器上负载最小的 region（冷却外、
     * 租约未过期优先）迁往最闲调度器，每轮限量。
     * 迁移不丢消息（见 {@link #migrate}）。
     *
     * @return 本轮迁移数
     */
    public int rebalance(final long nowNanos) {
        rebalanceRounds.increment();
        if (schedulers.size() < 2) {
            exchangeLoads();
            return 0;
        }
        int moved = 0;
        while (moved < params.maxMigrationsPerRound()) {
            final Map<Integer, LoadSnapshot.SchedulerLoad> loads = exchangeLoads();
            LoadSnapshot.SchedulerLoad busiest = null;
            LoadSnapshot.SchedulerLoad idlest = null;
            double total = 0;
            for (final LoadSnapshot.SchedulerLoad load : loads.values()) {
                total += load.score();
                if (busiest == null || load.score() > busiest.score()) {
                    busiest = load;
                }
                if (idlest == null || load.score() < idlest.score()) {
                    idlest = load;
                }
            }
            if (busiest == null || idlest == null
                    || busiest.schedulerId() == idlest.schedulerId()) {
                break;
            }
            final double average = total / loads.size();
            // 不均判定：最忙超过均值 (1+阈值) 且与最闲差
            // 超过均值阈值比例，避免低负载下无意义抖动。
            final AutonomousScheduler busiestScheduler =
                    scheduler(busiest.schedulerId());
            final AutonomousScheduler idlestScheduler =
                    scheduler(idlest.schedulerId());
            final boolean degradedDrain = busiestScheduler != null
                    && busiestScheduler.isDegraded()
                    && (idlestScheduler == null || !idlestScheduler.isDegraded())
                    && busiest.score() > idlest.score();
            if (!degradedDrain
                    && (busiest.score() <= average * (1.0 + params.imbalanceThreshold())
                    || busiest.score() - idlest.score()
                    <= average * params.imbalanceThreshold())) {
                break;
            }
            final Long candidate = pickMigrationCandidate(busiest, idlest, nowNanos);
            if (candidate == null) {
                break;
            }
            if (!migrate(candidate, idlest.schedulerId(), nowNanos)) {
                break;
            }
            moved++;
        }
        return moved;
    }

    /**
     * 选迁移候选：最忙调度器上负载分最小、冷却期外、
     * 且迁走后不使目标超过最忙当前负载的 region。
     * 租约过期 region 不迁（可能已销毁/停滞，先观察）。
     */
    private Long pickMigrationCandidate(final LoadSnapshot.SchedulerLoad busiest,
                                        final LoadSnapshot.SchedulerLoad idlest,
                                        final long nowNanos) {
        final List<LoadSnapshot.RegionLoad> sorted = new ArrayList<>(busiest.regions());
        sorted.sort(Comparator.comparingDouble(LoadSnapshot.RegionLoad::score));
        for (final LoadSnapshot.RegionLoad regionLoad : sorted) {
            final long regionId = regionLoad.regionId();
            final Long last = lastMigrationNanos.get(regionId);
            if (last != null && nowNanos - last < params.migrationCooldownNanos()) {
                continue;
            }
            final Assignment assignment = assignments.get(regionId);
            if (assignment == null
                    || assignment.schedulerId() != busiest.schedulerId()) {
                continue;
            }
            if (nowNanos > assignment.leaseExpiryNanos()) {
                leaseExpiredSeen.increment();
                continue;
            }
            if (idlest.score() + regionLoad.score() > busiest.score()) {
                continue; // 迁过去反而更忙：跳过（更大的更不用看）
            }
            return regionId;
        }
        return null;
    }

    /**
     * 按顶层骨架再平衡指令迁移一个 region（hybrid，§13）：
     * 源/目标由骨架按上递数据判定，此处只执行——复用
     * {@link #pickMigrationCandidate} 选候选（冷却/租约/
     * 迁后不更忙的保护不变）与 {@link #migrate} 落地，
     * 不做 exchangeLoads 广播、不做健康判定（hybrid 下
     * 那两套周期机制已上递骨架计划）。候选负载用源/目标
     * 当前 publishLoad 快照，与骨架分组负载同口径。
     *
     * @return true = 已迁移；false = 源/目标无效或无候选
     */
    public boolean migrateBest(final int sourceSchedulerId,
                               final int targetSchedulerId,
                               final long nowNanos) {
        if (sourceSchedulerId == targetSchedulerId) {
            return false;
        }
        final AutonomousScheduler source = scheduler(sourceSchedulerId);
        final AutonomousScheduler target = scheduler(targetSchedulerId);
        if (source == null || target == null) {
            return false;
        }
        final Long candidate = pickMigrationCandidate(
                source.publishLoad(), target.publishLoad(), nowNanos);
        return candidate != null
                && migrate(candidate, targetSchedulerId, nowNanos);
    }

    /**
     * 迁移 region 归属（epoch/租约保护，不丢消息）：
     * epoch 递增 → 归属从源调度器切到目标调度器 →
     * region 单元更新 B 层 home/epoch。邮箱、重试队列、
     * 本地 epoch、去重集都在 region 单元对象内，整体
     * 转移不丢失；B 层队列中旧 epoch 任务领取时校验
     * 并以新 epoch 重入队。
     *
     * <p>§14.4 所有权转移原子性：全程持 assignmentLock，
     * 分配表 MIGRATING → 源摘除 → 目标接入（单元
     * home/epoch 同步更新）→ ACTIVE 在同一临界区完成，
     * 并发分配/迁移/摘除看不到中间态；任一时刻 region
     * 只归属一个自治调度器。B 层已领取任务的所有权
     * 令牌不受迁移影响（领取者结清），未领取旧 epoch
     * 任务领取时重入队换新令牌，不重复执行。</p>
     *
     * @return true = 已迁移；false = 无分配/已在目标/单元缺失
     */
    public boolean migrate(final long regionId, final int targetSchedulerId,
                           final long nowNanos) {
        synchronized (assignmentLock) {
            final Assignment current = assignments.get(regionId);
            if (current == null || current.schedulerId() == targetSchedulerId) {
                return false;
            }
            final AutonomousScheduler source = scheduler(current.schedulerId());
            final AutonomousScheduler target = scheduler(targetSchedulerId);
            if (source == null || target == null) {
                return false;
            }
            final RegionLocalScheduler unit = source.region(regionId);
            if (unit == null) {
                return false;
            }
            final long newEpoch = current.epoch() + 1;
            assignments.put(regionId, new Assignment(regionId, targetSchedulerId,
                    newEpoch, nowNanos + params.assignmentLeaseNanos(),
                    AssignmentState.MIGRATING));
            source.removeRegion(regionId);
            target.addRegion(unit, newEpoch);
            assignments.put(regionId, new Assignment(regionId, targetSchedulerId,
                    newEpoch, nowNanos + params.assignmentLeaseNanos(),
                    AssignmentState.ACTIVE));
            lastMigrationNanos.put(regionId, nowNanos);
            migrations.increment();
            LOGGER.info("[DistributedScheduling] Region #{} migrated scheduler "
                            + "{} -> {} (epoch {} -> {})",
                    regionId, current.schedulerId(), targetSchedulerId,
                    current.epoch(), newEpoch);
            return true;
        }
    }

    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("autonomous_schedulers", schedulers.size());
        stats.put("assigned_regions", assignments.size());
        stats.put("region_assignments", assigned.sum());
        stats.put("region_migrations", migrations.sum());
        stats.put("rebalance_rounds", rebalanceRounds.sum());
        stats.put("lease_renewals", leaseRenewals.sum());
        stats.put("lease_expired_seen", leaseExpiredSeen.sum());
        stats.put("scheduler_degraded_transitions", degradedTransitions.sum());
        stats.put("scheduler_recovered_transitions", recoveredTransitions.sum());
        stats.put("degraded_schedulers", schedulers.stream()
                .filter(AutonomousScheduler::isDegraded).count());
        final List<Map<String, Object>> perScheduler = new ArrayList<>();
        for (final AutonomousScheduler scheduler : schedulers) {
            perScheduler.add(scheduler.getStats());
        }
        stats.put("schedulers", perScheduler);
        return stats;
    }
}
