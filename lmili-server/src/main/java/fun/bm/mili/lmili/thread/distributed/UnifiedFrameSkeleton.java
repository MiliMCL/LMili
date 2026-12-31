package fun.bm.mili.lmili.thread.distributed;

import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * 统一调度顶层骨架 —— hybrid 模式的上层（见
 * DISTRIBUTED-SCHEDULING.md §12）。
 *
 * <p>定位：统一调度不再直接执行 region tick，而是作为
 * <b>顶层骨架</b>定义全局帧节奏、phase 顺序与跨 region
 * 一致性边界，并把全局预算下发给分布式底层（三层
 * C/A/B + region 单元）自治执行。上下层通过两个明确
 * 接口耦合，不是套壳：</p>
 * <ul>
 *   <li><b>下行（骨架 → 底层）</b>：每 region 每 tick
 *       {@link #beginFrame} 发放 {@link FramePermit}——
 *       全局帧号、canonical phase 序（commit → chunk →
 *       entity → block-entity，与旧统一 DAG 串行边同序）、
 *       本帧 drain 预算、无绑定领取预算、LOW 任务准入、
 *       跨 region 消息 commit 水位（watermark）。</li>
 *   <li><b>上行（底层 → 骨架）</b>：region 单元经
 *       {@link FramePermit#reportPhase} 上报 phase 推进，
 *       tick 结束 {@link #endFrame} 上报负载/积压/背压/
 *       过载（{@link RegionReport}）。骨架据此推进全局
 *       frontier（活跃 region 已完成帧的最小值）、重算
 *       下一周期全局预算计划（{@link BudgetPlan}），
 *       再经下一帧许可下发 —— 闭环反馈。</li>
 * </ul>
 *
 * <p><b>一致性边界（有界偏斜，不是锁步屏障）</b>：帧号是
 * 全局逻辑时钟（默认 50ms/帧，与 20 TPS 名义周期对齐），
 * region 之间不互相等待 —— 等待会把最慢 region 的延迟
 * 传染给所有 region，正是分布式底层要避免的。骨架只
 * 约束跨 region 消息的 commit 时机：消息在 prepare 时
 * 打上源帧号，目标 commit 时要求源帧号 ≤ watermark
 * （frontier + maxSkewFrames）。即快 region 的跨区操作
 * 最多领先慢 region maxSkew 帧落地；超龄消息由目标
 * 单元强制放行（逃生阀，计数暴露），frontier 停滞
 * （活跃窗口内无上报）时水位失效开放，永不把消息
 * 无限期扣住。</p>
 *
 * <p><b>全局预算</b>：计划周期（默认 1s）由 tick 路径
 * 机会式重算（CAS 单执行者，与 C 层再平衡同一纪律，
 * 不自建线程）。全局过载比例高时缩减协调类预算
 * （drain 规模、无绑定领取、LOW 准入），把 tick 预算
 * 留给 phase 本体；积压重的 region 在许可层获得
 * drain 加成。phase 本体永不受骨架节流 —— 骨架管
 * 协调节奏，不管模拟质量。</p>
 *
 * <p>热路径成本：beginFrame/endFrame 各一次 CHM 查找 +
 * volatile 读计划快照；reportPhase 一次状态校验 +
 * EMA 更新。无全局锁、无等待、无线程创建。</p>
 */
public final class UnifiedFrameSkeleton {

    /** canonical phase 序：与旧统一 DAG 串行边同序，commit 在 phase 本体之前。 */
    public enum Phase {
        COMMIT,
        CHUNK,
        ENTITY,
        BLOCK_ENTITY
    }

    /** canonical phase 顺序表（骨架定义，底层按此推进并上报）。 */
    public static final List<Phase> PHASE_ORDER = List.of(Phase.values());

    /**
     * 骨架参数。
     *
     * @param framePeriodNanos   全局帧周期（默认 50ms）
     * @param maxSkewFrames      commit 水位允许领先 frontier 的帧数
     * @param planIntervalNanos  全局预算计划重算间隔
     * @param activeWindowNanos  region 活跃窗口（超窗不计入 frontier）
     * @param baseDrainBudget    每帧 drain 预算基准（与 region 单元配置同源）
     * @param baseUnboundBudget  每帧无绑定领取预算基准
     * @param commitGateForceAgeEpochs commit 门逃生阀：消息在目标
     *                           邮箱等待超此 epoch 数强制放行
     */
    public record Params(long framePeriodNanos,
                         long maxSkewFrames,
                         long planIntervalNanos,
                         long activeWindowNanos,
                         int baseDrainBudget,
                         int baseUnboundBudget,
                         int commitGateForceAgeEpochs) {
        public Params {
            framePeriodNanos = Math.max(1_000_000L, framePeriodNanos);
            maxSkewFrames = Math.max(0L, maxSkewFrames);
            planIntervalNanos = Math.max(10_000_000L, planIntervalNanos);
            activeWindowNanos = Math.max(planIntervalNanos, activeWindowNanos);
            baseDrainBudget = Math.max(1, baseDrainBudget);
            baseUnboundBudget = Math.max(0, baseUnboundBudget);
            commitGateForceAgeEpochs = Math.max(1, commitGateForceAgeEpochs);
        }

        /** 生产默认值（50ms 帧、偏斜 4 帧、计划 1s、活跃窗 5s）。 */
        public static Params defaults(final int baseDrainBudget,
                                      final int baseUnboundBudget) {
            return new Params(50_000_000L, 4L, 1_000_000_000L,
                    5_000_000_000L, baseDrainBudget, baseUnboundBudget, 20);
        }
    }

    /**
     * 底层上行报告：region 单元在帧开始/结束时上报的
     * 负载与积压快照（累计计数由骨架做差分）。
     */
    public record RegionReport(int mailboxSize,
                               int retrySize,
                               int localQueued,
                               boolean overloaded,
                               long tickEmaNanos,
                               long committedTotal,
                               long backpressureTotal,
                               long gateHeldTotal,
                               long gateForcedTotal) {
        /** 协调积压总量（邮箱 + 重试 + 本地队列）。 */
        public int backlog() {
            return mailboxSize + retrySize + localQueued;
        }

        public static RegionReport empty() {
            return new RegionReport(0, 0, 0, false, 0L, 0L, 0L, 0L, 0L);
        }
    }

    /**
     * 全局预算计划：骨架按周期重算并原子发布，beginFrame
     * 只读快照。generation 单调递增，许可携带其计划代号
     * 以便对账「本帧预算出自哪一版计划」。
     */
    public record BudgetPlan(long generation,
                             long computedNanos,
                             long frontierFrame,
                             long watermarkFrame,
                             int drainScalePercent,
                             int unboundBudget,
                             boolean lowAdmitted,
                             double overloadedRatio,
                             int activeRegions,
                             long totalBacklog) {
    }

    /**
     * 帧许可：骨架下发给 region 单元的一帧执行许可。
     * 只由该 region 的 tick 线程使用（phase 游标非线程安全，
     * 与 region 租约同一约束）。
     */
    public static final class FramePermit {
        public final long regionId;
        /** 全局帧号（逻辑时钟，跨 region 可比）。 */
        public final long frameId;
        /** 本 region 的许可序号（单调，识别过期许可上报）。 */
        public final long permitSeq;
        /** 本帧 drain 预算上限（邮箱/本地任务/重试共用口径）。 */
        public final int drainBudget;
        /** 本帧 tick 后无绑定任务领取预算。 */
        public final int unboundClaimBudget;
        /** 本帧是否准入 LOW 本地任务。 */
        public final boolean lowTasksAdmitted;
        /** commit 水位：源帧号 ≤ 此值的跨 region 消息可 commit。 */
        public final long commitWatermarkFrame;
        /** commit 门逃生阀 epoch 数（见 Params）。 */
        public final int commitGateForceAgeEpochs;
        /** 本许可出自的预算计划代号。 */
        public final long planGeneration;

        private final UnifiedFrameSkeleton skeleton;
        private int nextPhaseOrdinal;
        private long lastPhaseNanos;

        private FramePermit(final UnifiedFrameSkeleton skeleton,
                            final long regionId, final long frameId,
                            final long permitSeq, final int drainBudget,
                            final int unboundClaimBudget,
                            final boolean lowTasksAdmitted,
                            final long commitWatermarkFrame,
                            final int commitGateForceAgeEpochs,
                            final long planGeneration,
                            final long issuedNanos) {
            this.skeleton = skeleton;
            this.regionId = regionId;
            this.frameId = frameId;
            this.permitSeq = permitSeq;
            this.drainBudget = drainBudget;
            this.unboundClaimBudget = unboundClaimBudget;
            this.lowTasksAdmitted = lowTasksAdmitted;
            this.commitWatermarkFrame = commitWatermarkFrame;
            this.commitGateForceAgeEpochs = commitGateForceAgeEpochs;
            this.planGeneration = planGeneration;
            this.lastPhaseNanos = issuedNanos;
        }

        /**
         * 上报 phase 推进（底层 → 骨架）：骨架校验 canonical
         * 序并计量 phase 耗时 EMA。乱序不阻断 tick（phase
         * 本体已由底层决定执行），计数暴露并重同步游标 ——
         * 骨架是秩序定义者与观测者，不做 tick 路径上的
         * 阻塞裁决。
         */
        public void reportPhase(@NotNull final Phase phase) {
            skeleton.onPhaseReport(this, phase);
        }

        /** commit 门判定：源帧号未打戳（-1）或 ≤ 水位即可 commit。 */
        public boolean commitAllowed(final long sourceFrame) {
            return sourceFrame < 0L || sourceFrame <= commitWatermarkFrame;
        }
    }

    /** 每 region 的骨架侧状态（只由该 region tick 线程写，计划重算线程读）。 */
    private static final class RegionState {
        volatile RegionReport lastReport = RegionReport.empty();
        volatile long lastCompletedFrame = -1L;
        volatile long lastReportNanos;
        volatile long permitSeq;
        volatile long committedBaseline;
        volatile long backpressureBaseline;
        volatile boolean baselineInitialized;
    }

    private final Params params;
    private final LongSupplier nanoClock;
    private final long startNanos;
    private final ConcurrentHashMap<Long, RegionState> regions =
            new ConcurrentHashMap<>();
    private volatile BudgetPlan plan;
    private final AtomicBoolean recomputing = new AtomicBoolean();
    private final AtomicLong planGeneration = new AtomicLong();

    // ---- 计数（/miperf 出口）----
    private final LongAdder framesIssued = new LongAdder();
    private final LongAdder framesCompleted = new LongAdder();
    private final LongAdder phaseReports = new LongAdder();
    private final LongAdder phaseViolations = new LongAdder();
    private final LongAdder stalePlanPermits = new LongAdder();
    private final LongAdder budgetAdjustments = new LongAdder();
    private final LongAdder plansComputed = new LongAdder();
    private final AtomicLongArray phaseEmaNanos =
            new AtomicLongArray(Phase.values().length);
    /** 窗口内背压增量（计划重算时消费并清零）。 */
    private final AtomicLong backpressureWindow = new AtomicLong();

    /** 生产装配：系统 nanoTime 时钟。 */
    public UnifiedFrameSkeleton(@NotNull final Params params) {
        this(params, System::nanoTime);
    }

    /** 显式时钟装配（测试注入假时钟）。 */
    public UnifiedFrameSkeleton(@NotNull final Params params,
                                @NotNull final LongSupplier nanoClock) {
        this.params = Objects.requireNonNull(params, "params");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.startNanos = nanoClock.getAsLong();
        this.plan = new BudgetPlan(0L, startNanos, 0L,
                params.maxSkewFrames(), 100, params.baseUnboundBudget(),
                true, 0.0, 0, 0L);
    }

    public Params params() {
        return params;
    }

    /** 当前全局帧号。 */
    public long currentFrame() {
        return frameAt(nanoClock.getAsLong());
    }

    private long frameAt(final long nowNanos) {
        return Math.max(0L, (nowNanos - startNanos) / params.framePeriodNanos());
    }

    /**
     * 发放一帧许可（骨架 → 底层）。预算由当前计划 +
     * 该 region 最新上报共同决定：全局规模先行，积压
     * 加成、过载收紧随后；水位取计划值，计划过期
     * （活跃窗内未重算）时失效开放到当前帧 + 偏斜，
     * 不因骨架自身停滞扣住 commit。
     */
    public FramePermit beginFrame(final long regionId,
                                  @NotNull final RegionReport report) {
        Objects.requireNonNull(report, "report");
        final long now = nanoClock.getAsLong();
        final long frameId = frameAt(now);
        final RegionState state = regions.computeIfAbsent(
                regionId, id -> new RegionState());
        state.lastReport = report;
        state.lastReportNanos = now;
        final BudgetPlan current = plan;

        int drainBudget = params.baseDrainBudget()
                * current.drainScalePercent() / 100;
        // 积压加成：邮箱/重试堆积的 region 本帧多 drain，
        // 上限 4 倍基准，防单 region 协调活挤占 tick。
        if (report.backlog() >= 256) {
            drainBudget = Math.min(params.baseDrainBudget() * 4,
                    drainBudget * 2);
        }
        if (report.overloaded()) {
            // 过载 region 协调预算减半（与单元自身过载
            // drain 比例取 min，不叠乘，见 RegionLocalScheduler）。
            drainBudget = Math.max(16, drainBudget / 2);
        }
        drainBudget = Math.max(1, drainBudget);
        if (drainBudget != params.baseDrainBudget()) {
            budgetAdjustments.increment();
        }

        long watermark = current.watermarkFrame();
        if (now - current.computedNanos() > params.activeWindowNanos()) {
            watermark = frameId + params.maxSkewFrames();
            stalePlanPermits.increment();
        }

        final boolean lowAdmitted = current.lowAdmitted() && !report.overloaded();
        final int unbound = report.overloaded() ? 0 : current.unboundBudget();
        framesIssued.increment();
        return new FramePermit(this, regionId, frameId,
                ++state.permitSeq, drainBudget, unbound, lowAdmitted,
                watermark, params.commitGateForceAgeEpochs(),
                current.generation(), now);
    }

    /**
     * 帧完成上报（底层 → 骨架）：更新 frontier 输入与
     * 背压差分，并机会式重算下一周期预算计划。
     */
    public void endFrame(@NotNull final FramePermit permit,
                         @NotNull final RegionReport report) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(report, "report");
        final long now = nanoClock.getAsLong();
        final RegionState state = regions.computeIfAbsent(
                permit.regionId, id -> new RegionState());
        state.lastReport = report;
        state.lastReportNanos = now;
        if (permit.frameId > state.lastCompletedFrame) {
            state.lastCompletedFrame = permit.frameId;
        }
        if (!state.baselineInitialized) {
            state.committedBaseline = report.committedTotal();
            state.backpressureBaseline = report.backpressureTotal();
            state.baselineInitialized = true;
        } else {
            final long backpressureDelta =
                    report.backpressureTotal() - state.backpressureBaseline;
            if (backpressureDelta > 0) {
                backpressureWindow.addAndGet(backpressureDelta);
            }
            state.committedBaseline = report.committedTotal();
            state.backpressureBaseline = report.backpressureTotal();
        }
        framesCompleted.increment();
        maybeRecomputePlan(now);
    }

    private void onPhaseReport(final FramePermit permit, final Phase phase) {
        phaseReports.increment();
        final long now = nanoClock.getAsLong();
        final long elapsed = now - permit.lastPhaseNanos;
        permit.lastPhaseNanos = now;
        if (phase.ordinal() != permit.nextPhaseOrdinal) {
            phaseViolations.increment();
        }
        permit.nextPhaseOrdinal = phase.ordinal() + 1;
        if (elapsed > 0) {
            final int idx = phase.ordinal();
            long ema = phaseEmaNanos.get(idx);
            while (!phaseEmaNanos.compareAndSet(idx, ema,
                    ema == 0 ? elapsed : ema + ((elapsed - ema) >> 3))) {
                ema = phaseEmaNanos.get(idx);
            }
        }
    }

    /**
     * 机会式重算预算计划：间隔到且 CAS 抢到才算，
     * 其余 tick 线程直接跳过（与 C 层 maybeRebalance
     * 同一纪律，不阻塞 tick）。
     */
    public boolean maybeRecomputePlan(final long nowNanos) {
        if (nowNanos - plan.computedNanos() < params.planIntervalNanos()) {
            return false;
        }
        if (!recomputing.compareAndSet(false, true)) {
            return false;
        }
        try {
            // 双检：等 CAS 期间可能已被别的线程算过。
            if (nowNanos - plan.computedNanos() < params.planIntervalNanos()) {
                return false;
            }
            plan = computePlan(nowNanos);
            plansComputed.increment();
            return true;
        } finally {
            recomputing.set(false);
        }
    }

    /** 立即重算（诊断/测试用）。 */
    public BudgetPlan recomputePlanNow() {
        final long now = nanoClock.getAsLong();
        plan = computePlan(now);
        plansComputed.increment();
        return plan;
    }

    private BudgetPlan computePlan(final long nowNanos) {
        final long currentFrame = frameAt(nowNanos);
        long frontier = currentFrame;
        int active = 0;
        int overloaded = 0;
        long totalBacklog = 0L;
        boolean anyCompleted = false;
        for (final RegionState state : regions.values()) {
            if (nowNanos - state.lastReportNanos > params.activeWindowNanos()) {
                continue; // 停滞/已卸载 region 不拖住 frontier
            }
            active++;
            if (state.lastReport.overloaded()) {
                overloaded++;
            }
            totalBacklog += state.lastReport.backlog();
            if (state.lastCompletedFrame >= 0) {
                frontier = anyCompleted
                        ? Math.min(frontier, state.lastCompletedFrame)
                        : state.lastCompletedFrame;
                anyCompleted = true;
            }
        }
        if (!anyCompleted) {
            frontier = currentFrame;
        }
        final double overloadedRatio = active == 0
                ? 0.0 : (double) overloaded / active;
        final long backpressure = backpressureWindow.getAndSet(0L);

        // 全局预算策略：过载面越大，协调类预算收得越紧；
        // 背压洪泛同样暂停无绑定领取。phase 本体不受影响。
        final int drainScale;
        final int unbound;
        final boolean lowAdmitted;
        if (overloadedRatio >= 0.5) {
            drainScale = 50;
            unbound = 0;
            lowAdmitted = false;
        } else if (overloadedRatio >= 0.25 || backpressure > 0) {
            drainScale = 75;
            unbound = backpressure > 0 ? 0 : params.baseUnboundBudget();
            lowAdmitted = true;
        } else {
            drainScale = 100;
            unbound = params.baseUnboundBudget();
            lowAdmitted = true;
        }
        return new BudgetPlan(planGeneration.incrementAndGet(), nowNanos,
                frontier, frontier + params.maxSkewFrames(),
                drainScale, unbound, lowAdmitted,
                overloadedRatio, active, totalBacklog);
    }

    /** region 销毁：摘除骨架侧状态，不再计入 frontier。 */
    public void forgetRegion(final long regionId) {
        regions.remove(regionId);
    }

    /** 关停：清空全部 region 状态。 */
    public void clear() {
        regions.clear();
    }

    /** 当前预算计划快照。 */
    public BudgetPlan currentPlan() {
        return plan;
    }

    /** 聚合统计（/miperf 出口，前缀 frame_）。 */
    public Map<String, Object> getStats() {
        final Map<String, Object> stats = new LinkedHashMap<>();
        final BudgetPlan current = plan;
        stats.put("frame_current", currentFrame());
        stats.put("frame_frontier", current.frontierFrame());
        stats.put("frame_watermark", current.watermarkFrame());
        stats.put("frame_skew", currentFrame() - current.frontierFrame());
        stats.put("frame_plan_generation", current.generation());
        stats.put("frame_drain_scale_percent", current.drainScalePercent());
        stats.put("frame_unbound_budget", current.unboundBudget());
        stats.put("frame_low_admitted", current.lowAdmitted());
        stats.put("frame_overloaded_ratio",
                Math.round(current.overloadedRatio() * 1000.0) / 1000.0);
        stats.put("frame_active_regions", current.activeRegions());
        stats.put("frame_total_backlog", current.totalBacklog());
        stats.put("frame_issued", framesIssued.sum());
        stats.put("frame_completed", framesCompleted.sum());
        stats.put("frame_phase_reports", phaseReports.sum());
        stats.put("frame_phase_violations", phaseViolations.sum());
        stats.put("frame_stale_plan_permits", stalePlanPermits.sum());
        stats.put("frame_budget_adjustments", budgetAdjustments.sum());
        stats.put("frame_plans_computed", plansComputed.sum());
        for (final Phase phase : Phase.values()) {
            stats.put("frame_phase_" + phase.name().toLowerCase(java.util.Locale.ROOT)
                    + "_ema_nanos", phaseEmaNanos.get(phase.ordinal()));
        }
        return stats;
    }
}
