package fun.bm.mili.lmili.thread.distributed;

import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
 *       本帧最终 drain/无绑定预算、LOW 任务准入、过载
 *       判定、窃取许可与阈值、home 调度器降级状态、
 *       跨 region 消息 commit 水位（watermark）。hybrid
 *       下这些都是骨架的最终指令，底层不再本地复判。</li>
 *   <li><b>上行（底层 → 骨架）</b>：region 单元只在
 *       tick 结束 {@link #endFrame} 上递一次必要原始量
 *       （{@link RegionReport}：邮箱/重试/本地积压、
 *       tick EMA 原始值、背压累计、home 调度器 id）；
 *       {@code beginFrame} 用骨架存的上一报告发许可，
 *       不再每 tick 构造两次快照。骨架据此推进全局
 *       frontier（活跃 region 已完成帧的最小值）、按
 *       home 分组重算预算计划（{@link BudgetPlan}，含
 *       各调度器降级/窃取指令与再平衡源/目标），再经
 *       下一帧许可与目录应用下发 —— 闭环反馈。</li>
 * </ul>
 *
 * <p><b>分工（§13）</b>：非必要的判断上递统一——过载、
 * drain/LOW/unbound 最终预算、健康/降级、窃取许可、
 * 再平衡决策、commit 水位、帧节奏只在骨架判一次；
 * 必要的分布式自调度保留自治——region 本地 phase 序与
 * 邮箱两阶段、租约/epoch、B 层任务领取执行、C 层
 * 分配与迁移执行。骨架只下指令，不执行 tick、不领取
 * 任务、不直接迁移 region。</p>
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
 * 机会式重算（CAS 单执行者，不自建线程）。全局过载
 * 比例高时缩减协调类预算（drain 规模、无绑定领取、
 * LOW 准入），把 tick 预算留给 phase 本体；积压重的
 * region 在许可层获得 drain 加成；按 home 分组的
 * 调度器负载决定降级迟滞、窃取指令与再平衡源/目标。
 * phase 本体永不受骨架节流 —— 骨架管协调节奏，不管
 * 模拟质量。hybrid 下 C 层不再周期 exchangeLoads
 * 广播 peer view + 健康判定与骨架计划并行两套机制：
 * 健康/再平衡只由骨架计划判，目录把指令写回 A 层
 * 并经 C 层执行迁移。</p>
 *
 * <p>热路径成本：beginFrame 一次 CHM 查找 + volatile
 * 读计划/上一报告；endFrame 一次上递；reportPhase 只
 * 做 permit 本地序校验 + 违规计数（无 EMA CAS）。
 * 无全局锁、无等待、无线程创建。</p>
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
     * 骨架参数。hybrid 下骨架是唯一决策点，过载/降级/
     * 窃取/再平衡阈值都在此（目录装配从配置取值，与
     * 纯 distributed 的本地/C 层阈值同源）。
     *
     * @param framePeriodNanos   全局帧周期（默认 50ms）
     * @param maxSkewFrames      commit 水位允许领先 frontier 的帧数
     * @param planIntervalNanos  全局预算计划重算间隔
     * @param activeWindowNanos  region 活跃窗口（超窗不计入 frontier）
     * @param baseDrainBudget    每帧 drain 预算基准（与 region 单元配置同源）
     * @param baseUnboundBudget  每帧无绑定领取预算基准
     * @param commitGateForceAgeEpochs commit 门逃生阀：消息在目标
     *                           邮箱等待超此 epoch 数强制放行
     * @param tickBudgetNanos    过载判定阈值：上递 tick EMA
     *                           原始值超过此值即过载（骨架判，
     *                           region 单元不再本地判）
     * @param overloadEnabled    过载保护开关（关 = 永不过载）
     * @param overloadDrainPercent 过载时 drain 最终预算上限
     *                           占基准的百分比（下限 16）
     * @param imbalanceThreshold 再平衡不均阈值（相对均值比例）
     * @param degradedThreshold  降级触发阈值（负载分超均值比例，
     *                           恢复阈值为其一半，迟滞）
     * @param degradedRounds     降级所需连续超载计划轮数
     * @param stealMinDepth      窃取阈值基准（对端降级时减半）
     * @param healthCheckEnabled 健康/降级判定开关
     * @param reportMergeWindowNanos 非关键报告合并窗口（§14.1；
     *                           0 = 不合并）
     * @param backpressureSurgeThreshold 背压增量达到此值视为
     *                           关键报告立即上递（§14.1）
     * @param policyCooldownNanos 策略反向调整冷却（§14.3；
     *                           0 = 无冷却）
     * @param policyHysteresisRatio 全局预算策略进入/退出
     *                           阈值的滞回带宽（比例点，§14.3）
     * @param exceptionThreshold 异常隔离阈值：窗口内异常
     *                           达到此数隔离 region（§14.5）
     * @param exceptionWindowNanos 异常计数窗口
     * @param exceptionIsolationNanos 异常隔离时长
     */
    public record Params(long framePeriodNanos,
                         long maxSkewFrames,
                         long planIntervalNanos,
                         long activeWindowNanos,
                         int baseDrainBudget,
                         int baseUnboundBudget,
                         int commitGateForceAgeEpochs,
                         long tickBudgetNanos,
                         boolean overloadEnabled,
                         int overloadDrainPercent,
                         double imbalanceThreshold,
                         double degradedThreshold,
                         int degradedRounds,
                         int stealMinDepth,
                         boolean healthCheckEnabled,
                         long reportMergeWindowNanos,
                         long backpressureSurgeThreshold,
                         long policyCooldownNanos,
                         double policyHysteresisRatio,
                         int exceptionThreshold,
                         long exceptionWindowNanos,
                         long exceptionIsolationNanos) {
        public Params {
            framePeriodNanos = Math.max(1_000_000L, framePeriodNanos);
            maxSkewFrames = Math.max(0L, maxSkewFrames);
            planIntervalNanos = Math.max(10_000_000L, planIntervalNanos);
            activeWindowNanos = Math.max(planIntervalNanos, activeWindowNanos);
            baseDrainBudget = Math.max(1, baseDrainBudget);
            baseUnboundBudget = Math.max(0, baseUnboundBudget);
            commitGateForceAgeEpochs = Math.max(1, commitGateForceAgeEpochs);
            tickBudgetNanos = Math.max(1_000_000L, tickBudgetNanos);
            overloadDrainPercent = Math.max(1, Math.min(overloadDrainPercent, 100));
            imbalanceThreshold = Math.max(0.05, imbalanceThreshold);
            degradedThreshold = Math.max(0.05, degradedThreshold);
            degradedRounds = Math.max(1, degradedRounds);
            stealMinDepth = Math.max(1, stealMinDepth);
            reportMergeWindowNanos = Math.max(0L, reportMergeWindowNanos);
            backpressureSurgeThreshold =
                    Math.max(1L, backpressureSurgeThreshold);
            policyCooldownNanos = Math.max(0L, policyCooldownNanos);
            policyHysteresisRatio =
                    Math.max(0.0, Math.min(policyHysteresisRatio, 0.24));
            exceptionThreshold = Math.max(1, exceptionThreshold);
            exceptionWindowNanos = Math.max(1_000_000L, exceptionWindowNanos);
            exceptionIsolationNanos =
                    Math.max(0L, exceptionIsolationNanos);
        }

        /**
         * 兼容 §13 构造：§14 预防参数取默认——非关键报告
         * 合并窗 200ms、背压增量 ≥1 即关键、策略反向调整
         * 冷却 3s、预算滞回 0.07、异常 10s 内 3 次隔离 30s。
         */
        public Params(final long framePeriodNanos,
                      final long maxSkewFrames,
                      final long planIntervalNanos,
                      final long activeWindowNanos,
                      final int baseDrainBudget,
                      final int baseUnboundBudget,
                      final int commitGateForceAgeEpochs,
                      final long tickBudgetNanos,
                      final boolean overloadEnabled,
                      final int overloadDrainPercent,
                      final double imbalanceThreshold,
                      final double degradedThreshold,
                      final int degradedRounds,
                      final int stealMinDepth,
                      final boolean healthCheckEnabled) {
            this(framePeriodNanos, maxSkewFrames, planIntervalNanos,
                    activeWindowNanos, baseDrainBudget, baseUnboundBudget,
                    commitGateForceAgeEpochs, tickBudgetNanos,
                    overloadEnabled, overloadDrainPercent,
                    imbalanceThreshold, degradedThreshold, degradedRounds,
                    stealMinDepth, healthCheckEnabled,
                    200_000_000L, 1L, 3_000_000_000L, 0.07,
                    3, 10_000_000_000L, 30_000_000_000L);
        }

        /**
         * 兼容旧构造：过载阈值 40ms、过载 drain 上限 50%
         * （旧骨架减半口径；生产装配传配置的
         * overload-drain-percent，与旧「本地 25% 与骨架
         * 50% 取 min」的最终预算一致）、不均 25%、降级
         * 50%/3 轮、窃取阈值 8、健康判定开。
         */
        public Params(final long framePeriodNanos,
                      final long maxSkewFrames,
                      final long planIntervalNanos,
                      final long activeWindowNanos,
                      final int baseDrainBudget,
                      final int baseUnboundBudget,
                      final int commitGateForceAgeEpochs) {
            this(framePeriodNanos, maxSkewFrames, planIntervalNanos,
                    activeWindowNanos, baseDrainBudget, baseUnboundBudget,
                    commitGateForceAgeEpochs, 40_000_000L, true, 50,
                    0.25, 0.5, 3, 8, true);
        }

        /** 生产默认值（50ms 帧、偏斜 4 帧、计划 1s、活跃窗 5s）。 */
        public static Params defaults(final int baseDrainBudget,
                                      final int baseUnboundBudget) {
            return new Params(50_000_000L, 4L, 1_000_000_000L,
                    5_000_000_000L, baseDrainBudget, baseUnboundBudget, 20);
        }
    }

    /**
     * 底层上行报告：只上递骨架决策必需的原始量，每 tick
     * 只在 {@link #endFrame} 上递一次。过载/降级/窃取/
     * 再平衡等判断不在此预判——tick EMA 只报原始值，
     * 由骨架按 {@link Params#tickBudgetNanos} 判定；
     * commit/gate 累计不参与决策，不再上递（仍在
     * region 单元本地计数与 stats 中）。
     *
     * @param homeSchedulerId 归属自治调度器 id（骨架按此
     *                        分组算各调度器负载；-1 = 未分配）
     * @param reportSeq       region 级单调报告序号（§14.2；
     *                        0 = 未编号旧构造，骨架不做
     *                        序号丢弃；生产快照从 1 起递增）
     * @param basedOnPlanGeneration 本报告所依据的帧许可
     *                        计划代号（对账状态版本）
     */
    public record RegionReport(int mailboxSize,
                               int retrySize,
                               int localQueued,
                               long tickEmaNanos,
                               long backpressureTotal,
                               int homeSchedulerId,
                               long reportSeq,
                               long basedOnPlanGeneration) {
        /** 兼容旧构造：未编号报告（reportSeq=0）。 */
        public RegionReport(final int mailboxSize, final int retrySize,
                            final int localQueued, final long tickEmaNanos,
                            final long backpressureTotal,
                            final int homeSchedulerId) {
            this(mailboxSize, retrySize, localQueued, tickEmaNanos,
                    backpressureTotal, homeSchedulerId, 0L, -1L);
        }

        /** 协调积压总量（邮箱 + 重试 + 本地队列）。 */
        public int backlog() {
            return mailboxSize + retrySize + localQueued;
        }

        public static RegionReport empty() {
            return new RegionReport(0, 0, 0, 0L, 0L, -1);
        }
    }

    /** 异常报告类别（§14.5 独立通道，不合并、不节流）。 */
    public enum ExceptionKind {
        PHASE,
        MAILBOX_COMMIT,
        LOCAL_TASK,
        DISTRIBUTED_TASK,
        LEASE_CONFLICT
    }

    /**
     * 单个自治调度器的下行指令（骨架计划按 home 分组
     * 上递数据算出）：降级状态、窃取许可与有效阈值。
     * 目录把 degraded 写回 A 层（供 C 层分配避开降级者），
     * 许可把 steal 指令带给 tick 载体领取无绑定任务。
     */
    public record SchedulerDirective(int schedulerId,
                                     boolean degraded,
                                     boolean stealAllowed,
                                     int stealMinDepth,
                                     double loadScore,
                                     int regionCount,
                                     long totalTickEmaNanos,
                                     long totalBacklog) {
    }

    /**
     * 全局预算计划：骨架按周期重算并原子发布，beginFrame
     * 只读快照。generation 单调递增，许可携带其计划代号
     * 以便对账「本帧预算出自哪一版计划」。
     *
     * @param schedulerDirectives 各调度器指令（按 home 分组
     *                            上递数据算出；无上递的调度器
     *                            不在表中，目录按未降级处理）
     * @param rebalanceSourceSchedulerId 再平衡源（最忙）调度器
     *                            id，-1 = 本轮不迁移
     * @param rebalanceTargetSchedulerId 再平衡目标（最闲）调度器 id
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
                             long totalBacklog,
                             Map<Integer, SchedulerDirective> schedulerDirectives,
                             int rebalanceSourceSchedulerId,
                             int rebalanceTargetSchedulerId) {
        public BudgetPlan {
            schedulerDirectives = schedulerDirectives == null
                    ? Map.of() : Map.copyOf(schedulerDirectives);
        }

        /** 兼容旧构造：无调度器指令、无再平衡指令。 */
        public BudgetPlan(final long generation,
                          final long computedNanos,
                          final long frontierFrame,
                          final long watermarkFrame,
                          final int drainScalePercent,
                          final int unboundBudget,
                          final boolean lowAdmitted,
                          final double overloadedRatio,
                          final int activeRegions,
                          final long totalBacklog) {
            this(generation, computedNanos, frontierFrame, watermarkFrame,
                    drainScalePercent, unboundBudget, lowAdmitted,
                    overloadedRatio, activeRegions, totalBacklog,
                    Map.of(), -1, -1);
        }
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
        /** 本帧 drain 最终预算（骨架已含全局规模/积压加成/过载上限，底层直接用）。 */
        public final int drainBudget;
        /** 本帧 tick 后无绑定任务领取最终预算（过载/全局收紧已含）。 */
        public final int unboundClaimBudget;
        /** 本帧是否准入 LOW 本地任务（最终判定，底层不再本地复判）。 */
        public final boolean lowTasksAdmitted;
        /** 本 region 是否过载（骨架按上一报告 tick EMA 判定）。 */
        public final boolean overloaded;
        /** 本帧是否允许窃取对端无绑定任务（骨架指令，底层不扫 peer）。 */
        public final boolean stealAllowed;
        /** 本帧有效窃取阈值（对端降级时骨架已减半）。 */
        public final int stealMinDepth;
        /** home 调度器是否降级（骨架健康判定）。 */
        public final boolean schedulerDegraded;
        /** commit 水位：源帧号 ≤ 此值的跨 region 消息可 commit。 */
        public final long commitWatermarkFrame;
        /** commit 门逃生阀 epoch 数（见 Params）。 */
        public final int commitGateForceAgeEpochs;
        /** 本许可出自的预算计划代号。 */
        public final long planGeneration;
        /** region 是否因异常被骨架隔离（§14.5：协调预算
         *  收紧到下限、LOW/unbound/窃取关闭，phase 照常）。 */
        public final boolean regionIsolated;

        private final UnifiedFrameSkeleton skeleton;
        private int nextPhaseOrdinal;

        private FramePermit(final UnifiedFrameSkeleton skeleton,
                            final long regionId, final long frameId,
                            final long permitSeq, final int drainBudget,
                            final int unboundClaimBudget,
                            final boolean lowTasksAdmitted,
                            final boolean overloaded,
                            final boolean stealAllowed,
                            final int stealMinDepth,
                            final boolean schedulerDegraded,
                            final long commitWatermarkFrame,
                            final int commitGateForceAgeEpochs,
                            final long planGeneration,
                            final boolean regionIsolated) {
            this.skeleton = skeleton;
            this.regionId = regionId;
            this.frameId = frameId;
            this.permitSeq = permitSeq;
            this.drainBudget = drainBudget;
            this.unboundClaimBudget = unboundClaimBudget;
            this.lowTasksAdmitted = lowTasksAdmitted;
            this.overloaded = overloaded;
            this.stealAllowed = stealAllowed;
            this.stealMinDepth = stealMinDepth;
            this.schedulerDegraded = schedulerDegraded;
            this.commitWatermarkFrame = commitWatermarkFrame;
            this.commitGateForceAgeEpochs = commitGateForceAgeEpochs;
            this.planGeneration = planGeneration;
            this.regionIsolated = regionIsolated;
        }

        /**
         * 上报 phase 推进（底层 → 骨架）：只做 permit 本地
         * canonical 序校验 + 违规计数（热路径无 EMA CAS、
         * 无时钟读）。乱序不阻断 tick（phase 本体已由底层
         * 决定执行），计数暴露并重同步游标 —— 骨架是秩序
         * 定义者与观测者，不做 tick 路径上的阻塞裁决。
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
        /** 上一 tick endFrame 上递的报告；beginFrame 据此发许可。 */
        volatile RegionReport lastReport = RegionReport.empty();
        volatile long lastCompletedFrame = -1L;
        volatile long lastReportNanos;
        volatile long permitSeq;
        volatile long backpressureBaseline;
        volatile boolean baselineInitialized;
        // §14.1 合并：待合并的非关键报告聚合 + 上次接受时刻
        volatile RegionReport pendingMerged;
        volatile long lastAcceptedReportNanos = Long.MIN_VALUE / 2;
        volatile boolean reportAcceptedOnce;
        // §14.2 序号：已接受的最大报告序号
        volatile long lastReportSeq;
        // §14.5 异常通道：窗口计数与隔离截止时刻
        volatile long exceptionWindowStartNanos;
        volatile int exceptionCountInWindow;
        volatile long isolatedUntilNanos;
    }

    /** 按 home 分组的上递聚合（计划重算时临时构造）。 */
    private static final class SchedulerAggregate {
        int regionCount;
        long totalTickEmaNanos;
        long totalBacklog;
        double loadScore;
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
    /** 窗口内背压增量（计划重算时消费并清零）。 */
    private final AtomicLong backpressureWindow = new AtomicLong();
    /** 健康迟滞状态：连续超载计划轮数 / 当前降级（schedulerId → 状态）。 */
    private final ConcurrentHashMap<Integer, Integer> overloadRounds =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Boolean> degradedSchedulers =
            new ConcurrentHashMap<>();
    // ---- §14 预防计数 ----
    private final LongAdder reportsAccepted = new LongAdder();
    private final LongAdder reportsMerged = new LongAdder();
    private final LongAdder reportsCritical = new LongAdder();
    private final LongAdder staleReportsDropped = new LongAdder();
    private final LongAdder stalePermitsDropped = new LongAdder();
    private final LongAdder oscillationSuppressed = new LongAdder();
    private final LongAdder exceptionsReported = new LongAdder();
    private final LongAdder exceptionIsolations = new LongAdder();
    // ---- §14.3 策略震荡状态（只由计划重算线程写）----
    /** 全局预算等级：0 正常 / 1 收紧 / 2 严收紧。 */
    private volatile int budgetLevel;
    private volatile long lastBudgetLevelChangeNanos = Long.MIN_VALUE / 2;
    private final ConcurrentHashMap<Integer, Long> lastDegradedChangeNanos =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Boolean> lastStealAllowed =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, Long> lastStealChangeNanos =
            new ConcurrentHashMap<>();
    private volatile int lastRebalanceSource = -1;
    private volatile int lastRebalanceTarget = -1;
    private volatile long lastRebalanceIssuedNanos = Long.MIN_VALUE / 2;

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

    /** 过载判定（骨架唯一判定点）：上递 tick EMA 原始值超预算。 */
    public boolean isOverloaded(@NotNull final RegionReport report) {
        return params.overloadEnabled()
                && report.tickEmaNanos() > params.tickBudgetNanos();
    }

    /**
     * 发放一帧许可（骨架 → 底层）。只用骨架存的上一
     * tick 报告（每 tick 只在 endFrame 上递一次，首帧
     * 用空报告）：过载在此判定，drain/LOW/unbound 为
     * 最终预算，窃取/降级指令取当前计划中 home 调度器
     * 的指令（计划尚未覆盖该 home 时不窃取、未降级——
     * 只领自己 home 的无绑定任务，下一计划周期即有
     * 指令）。水位取计划值，计划过期（活跃窗内未重算）
     * 时失效开放到当前帧 + 偏斜，不因骨架自身停滞
     * 扣住 commit。
     */
    public FramePermit beginFrame(final long regionId) {
        final long now = nanoClock.getAsLong();
        final long frameId = frameAt(now);
        final RegionState state = regions.computeIfAbsent(regionId, id -> {
            final RegionState created = new RegionState();
            created.lastReportNanos = now;
            return created;
        });
        final RegionReport report = state.lastReport;
        final BudgetPlan current = plan;
        final boolean overloaded = isOverloaded(report);

        int drainBudget = params.baseDrainBudget()
                * current.drainScalePercent() / 100;
        // 积压加成：邮箱/重试堆积的 region 本帧多 drain，
        // 上限 4 倍基准，防单 region 协调活挤占 tick。
        if (report.backlog() >= 256) {
            drainBudget = Math.min(params.baseDrainBudget() * 4,
                    drainBudget * 2);
        }
        if (overloaded) {
            // 过载最终上限：基准 × 过载保留比例（下限 16
            // 防饿死），与全局规模/积压加成取 min 不叠乘。
            // 生产比例取配置 overload-drain-percent，与旧
            // 「本地比例与骨架减半取 min」最终预算一致。
            final int overloadCap = Math.max(16,
                    params.baseDrainBudget() * params.overloadDrainPercent() / 100);
            drainBudget = Math.min(drainBudget, overloadCap);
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

        final SchedulerDirective directive =
                current.schedulerDirectives().get(report.homeSchedulerId());
        // §14.5 异常隔离：协调预算收紧到下限、LOW/unbound/
        // 窃取关闭，phase 本体照常（隔离的是协调面，
        // 不是模拟；到期自动解除）。
        final boolean isolated = now < state.isolatedUntilNanos;
        if (isolated) {
            drainBudget = Math.min(drainBudget, 16);
        }
        final boolean lowAdmitted =
                current.lowAdmitted() && !overloaded && !isolated;
        final int unbound = overloaded || isolated
                ? 0 : current.unboundBudget();
        framesIssued.increment();
        return new FramePermit(this, regionId, frameId,
                ++state.permitSeq, drainBudget, unbound, lowAdmitted,
                overloaded,
                !isolated && directive != null && directive.stealAllowed(),
                directive != null ? directive.stealMinDepth()
                        : params.stealMinDepth(),
                directive != null && directive.degraded(),
                watermark, params.commitGateForceAgeEpochs(),
                current.generation(), isolated);
    }

    /**
     * 帧完成上递（底层 → 骨架，每 tick 唯一一次上递）：
     * 更新 frontier 输入、背压差分与上一报告，并机会式
     * 重算下一周期预算计划。
     *
     * <p>§14.1 上报合并：非关键报告（过载未翻转、背压
     * 增量未达激增阈值、积压未跨 256 加成线、home 未变）
     * 在合并窗口内只聚合进 pending（积压/背压取 max、
     * EMA/home/序号取最新），不替换已接受报告、不单独
     * 触发计划重算；窗口到期、关键报告到达或计划重算
     * 时 flush。frontier/活跃时刻每 tick 照常推进——
     * 合并的是决策输入，不是帧完成事实。关键报告立即
     * 接受。计数 frame_reports_accepted/merged/critical
     * 可见合并了多少。</p>
     *
     * <p>§14.2 状态过期：许可序号小于已发放最新序号
     * （旧许可迟到上递）或报告序号 ≤ 已接受最大序号时
     * 丢弃并计数，不覆盖更新的状态。</p>
     *
     * @return 本次是否重算了计划（目录据此应用降级/
     *         再平衡指令，见 RegionDirectory）
     */
    public boolean endFrame(@NotNull final FramePermit permit,
                            @NotNull final RegionReport report) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(report, "report");
        final long now = nanoClock.getAsLong();
        final RegionState state = regions.computeIfAbsent(
                permit.regionId, id -> new RegionState());
        if (permit.permitSeq < state.permitSeq) {
            stalePermitsDropped.increment();
            return false;
        }
        if (report.reportSeq() > 0
                && report.reportSeq() <= state.lastReportSeq) {
            staleReportsDropped.increment();
            return false;
        }
        state.lastReportNanos = now;
        if (permit.frameId > state.lastCompletedFrame) {
            state.lastCompletedFrame = permit.frameId;
        }
        framesCompleted.increment();

        final boolean critical = isCriticalReport(state, report);
        if (!critical && state.reportAcceptedOnce
                && now - state.lastAcceptedReportNanos
                        < params.reportMergeWindowNanos()) {
            state.pendingMerged = aggregateMerged(state.pendingMerged, report);
            if (report.reportSeq() > 0) {
                state.lastReportSeq = report.reportSeq();
            }
            reportsMerged.increment();
            // 合并报告不单独触发重算；但计划间隔已到时
            // 照常机会式重算（重算前 flush pending）。
            return maybeRecomputePlan(now);
        }
        acceptReport(state, report, now);
        if (critical) {
            reportsCritical.increment();
        }
        return maybeRecomputePlan(now);
    }

    /** 关键报告判定（§14.1）：立即上递，不进合并窗口。 */
    private boolean isCriticalReport(final RegionState state,
                                     final RegionReport report) {
        if (!state.reportAcceptedOnce) {
            return true; // 首份报告建立基线
        }
        final RegionReport last = state.lastReport;
        if (isOverloaded(report) != isOverloaded(last)) {
            return true; // 过载翻转
        }
        if (report.homeSchedulerId() != last.homeSchedulerId()) {
            return true; // 迁移后归属变化，分组口径变了
        }
        if (report.backpressureTotal() - last.backpressureTotal()
                >= params.backpressureSurgeThreshold()) {
            return true; // 背压激增
        }
        // 积压跨 drain 加成线（256）任一方向
        return (last.backlog() >= 256) != (report.backlog() >= 256);
    }

    /** 合并聚合：积压分量/背压取 max（不低估压力），
     *  EMA/home/序号/计划代号取最新。 */
    private static RegionReport aggregateMerged(final RegionReport pending,
                                                final RegionReport report) {
        if (pending == null) {
            return report;
        }
        return new RegionReport(
                Math.max(pending.mailboxSize(), report.mailboxSize()),
                Math.max(pending.retrySize(), report.retrySize()),
                Math.max(pending.localQueued(), report.localQueued()),
                report.tickEmaNanos(),
                Math.max(pending.backpressureTotal(),
                        report.backpressureTotal()),
                report.homeSchedulerId(),
                Math.max(pending.reportSeq(), report.reportSeq()),
                report.basedOnPlanGeneration());
    }

    /** 接受一份报告为最新决策输入（合并 pending 一并 flush）。 */
    private void acceptReport(final RegionState state,
                              final RegionReport report,
                              final long now) {
        final RegionReport effective =
                aggregateMerged(state.pendingMerged, report);
        state.pendingMerged = null;
        state.lastReport = effective;
        state.lastAcceptedReportNanos = now;
        state.reportAcceptedOnce = true;
        if (effective.reportSeq() > 0) {
            state.lastReportSeq = effective.reportSeq();
        }
        if (!state.baselineInitialized) {
            state.backpressureBaseline = effective.backpressureTotal();
            state.baselineInitialized = true;
        } else {
            final long backpressureDelta =
                    effective.backpressureTotal() - state.backpressureBaseline;
            if (backpressureDelta > 0) {
                backpressureWindow.addAndGet(backpressureDelta);
            }
            state.backpressureBaseline = effective.backpressureTotal();
        }
        reportsAccepted.increment();
    }

    /** 计划重算前 flush 全部 pending 合并报告（聚合窗口到期语义）。 */
    private void flushPendingReports(final long now) {
        for (final RegionState state : regions.values()) {
            final RegionReport pending = state.pendingMerged;
            if (pending != null) {
                acceptReport(state, pending, now);
            }
        }
    }

    /**
     * 异常报告独立通道（§14.5）：不合并、不节流、不受
     * 报告序号/合并窗口影响，每次调用立即计数并更新
     * region 异常窗口；窗口内达到阈值则隔离该 region
     * 一段时间（许可协调预算收紧，见 beginFrame），
     * 到期自动解除。异常通道本身永不抛异常——报告失败
     * 不能掩盖原始异常。
     *
     * @return 本次是否触发（或延长）隔离
     */
    public boolean reportException(final long regionId,
                                   @NotNull final ExceptionKind kind) {
        Objects.requireNonNull(kind, "kind");
        final long now = nanoClock.getAsLong();
        final RegionState state = regions.computeIfAbsent(regionId, id -> {
            final RegionState created = new RegionState();
            created.lastReportNanos = now;
            return created;
        });
        exceptionsReported.increment();
        synchronized (state) {
            if (now - state.exceptionWindowStartNanos
                    > params.exceptionWindowNanos()) {
                state.exceptionWindowStartNanos = now;
                state.exceptionCountInWindow = 0;
            }
            state.exceptionCountInWindow++;
            if (state.exceptionCountInWindow >= params.exceptionThreshold()) {
                final boolean newlyIsolated =
                        now >= state.isolatedUntilNanos;
                state.isolatedUntilNanos =
                        now + params.exceptionIsolationNanos();
                if (newlyIsolated) {
                    exceptionIsolations.increment();
                }
                return true;
            }
            return false;
        }
    }

    /** region 当前是否处于异常隔离期。 */
    public boolean isRegionIsolated(final long regionId) {
        final RegionState state = regions.get(regionId);
        return state != null
                && nanoClock.getAsLong() < state.isolatedUntilNanos;
    }

    private void onPhaseReport(final FramePermit permit, final Phase phase) {
        phaseReports.increment();
        if (phase.ordinal() != permit.nextPhaseOrdinal) {
            phaseViolations.increment();
        }
        permit.nextPhaseOrdinal = phase.ordinal() + 1;
    }

    /**
     * 机会式重算预算计划：间隔到且 CAS 抢到才算，
     * 其余 tick 线程直接跳过（不阻塞 tick）。hybrid 下
     * 这是唯一的周期决策机制（不再与 C 层负载交换/
     * 再平衡周期并行）。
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

    /**
     * 重算计划：frontier/水位 + 全局预算 + 按 home 分组
     * 的调度器指令。调度器负载分与纯 distributed 的
     * LoadSnapshot 同口径（tick EMA 和 + 邮箱/重试积压
     * ×1000 + 本地队列积压 ×10000），避免两条路径对
     * 「谁忙」判断不一致。降级迟滞、窃取与再平衡规则
     * 与纯 distributed 的 C/A 层本地判定等价，只是
     * 决策点上递到骨架、输入换成上递报告：
     * <ul>
     *   <li>降级：负载分持续超均值 degradedThreshold
     *       达 degradedRounds 轮 → 降级；回落到均值
     *       (1+阈值/2) 内恢复；中间带保持原状态。</li>
     *   <li>窃取：降级者不窃取；自己积压达到窃取阈值
     *       不窃取；对端无积压（或未达有效阈值）不对端
     *       开启；任一对端降级时有效阈值减半。积压是
     *       上递的协调积压代理量，B 层领取纪律仍做
     *       最终把关（自己有任务只窃 HIGH 等）。</li>
     *   <li>再平衡：最忙超均值 (1+imbalance) 且与最闲
     *       差超均值 imbalance 时源=最忙、目标=最闲；
     *       最忙降级且最闲未降级时只要最忙更忙即迁
     *       （降级排空，与 C 层 degradedDrain 等价）。
     *       骨架只给源/目标，候选选择与迁移执行仍由
     *       C 层做（冷却/租约/epoch 保护不变）。</li>
     * </ul>
     */
    private BudgetPlan computePlan(final long nowNanos) {
        flushPendingReports(nowNanos);
        final long currentFrame = frameAt(nowNanos);
        long frontier = currentFrame;
        int active = 0;
        int overloaded = 0;
        long totalBacklog = 0L;
        boolean anyCompleted = false;
        final Map<Integer, SchedulerAggregate> byScheduler = new HashMap<>();
        for (final RegionState state : regions.values()) {
            if (nowNanos - state.lastReportNanos > params.activeWindowNanos()) {
                continue; // 停滞/已卸载 region 不拖住 frontier
            }
            active++;
            final RegionReport report = state.lastReport;
            if (isOverloaded(report)) {
                overloaded++;
            }
            totalBacklog += report.backlog();
            if (report.homeSchedulerId() >= 0) {
                final SchedulerAggregate aggregate = byScheduler.computeIfAbsent(
                        report.homeSchedulerId(), id -> new SchedulerAggregate());
                aggregate.regionCount++;
                aggregate.totalTickEmaNanos += report.tickEmaNanos();
                aggregate.totalBacklog += report.backlog();
                aggregate.loadScore += report.tickEmaNanos()
                        + report.mailboxSize() * 1_000.0
                        + report.retrySize() * 1_000.0
                        + report.localQueued() * 10_000.0;
            }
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

        // 全局预算策略（§14.3 滞回 + 冷却）：等级进入
        // 阈值 0.5/0.25，退出阈值各低一个滞回带宽，
        // 比例在阈值附近抖动不反复收紧/放松；收紧
        // （恶化）立即生效，放松（反向调整）在冷却期内
        // 抑制并计数。背压洪泛至少收紧到 1 级且暂停
        // 无绑定领取。phase 本体不受影响。
        final double hysteresis = params.policyHysteresisRatio();
        int desiredLevel;
        if (overloadedRatio >= 0.5
                || (budgetLevel >= 2 && overloadedRatio >= 0.5 - hysteresis)) {
            desiredLevel = 2;
        } else if (overloadedRatio >= 0.25 || backpressure > 0
                || (budgetLevel >= 1
                        && overloadedRatio >= 0.25 - hysteresis)) {
            desiredLevel = 1;
        } else {
            desiredLevel = 0;
        }
        if (desiredLevel < budgetLevel
                && nowNanos - lastBudgetLevelChangeNanos
                        < params.policyCooldownNanos()) {
            oscillationSuppressed.increment();
            desiredLevel = budgetLevel;
        }
        if (desiredLevel != budgetLevel) {
            budgetLevel = desiredLevel;
            lastBudgetLevelChangeNanos = nowNanos;
        }
        final int drainScale = budgetLevel == 2 ? 50
                : budgetLevel == 1 ? 75 : 100;
        final int unbound = budgetLevel == 2 || backpressure > 0
                ? 0 : params.baseUnboundBudget();
        final boolean lowAdmitted = budgetLevel < 2;

        // ---- 按 home 分组的调度器指令 ----
        // 已无活跃上递的调度器清掉迟滞状态，避免陈旧
        // 降级在 region 回归时误伤。
        overloadRounds.keySet().retainAll(byScheduler.keySet());
        degradedSchedulers.keySet().retainAll(byScheduler.keySet());
        double totalScore = 0.0;
        int busiestId = -1;
        int idlestId = -1;
        double busiestScore = -1.0;
        double idlestScore = Double.MAX_VALUE;
        for (final Map.Entry<Integer, SchedulerAggregate> entry
                : byScheduler.entrySet()) {
            final double score = entry.getValue().loadScore;
            totalScore += score;
            if (score > busiestScore) {
                busiestScore = score;
                busiestId = entry.getKey();
            }
            if (score < idlestScore) {
                idlestScore = score;
                idlestId = entry.getKey();
            }
        }
        final double averageScore = byScheduler.isEmpty()
                ? 0.0 : totalScore / byScheduler.size();

        // 健康/降级判定（迟滞）：单调度器/零负载不判定，
        // 健康开关关闭时一律未降级。
        if (!params.healthCheckEnabled()) {
            overloadRounds.clear();
            degradedSchedulers.clear();
        } else if (byScheduler.size() >= 2 && averageScore > 0) {
            for (final Map.Entry<Integer, SchedulerAggregate> entry
                    : byScheduler.entrySet()) {
                final int schedulerId = entry.getKey();
                final double score = entry.getValue().loadScore;
                if (score > averageScore * (1.0 + params.degradedThreshold())) {
                    final int rounds = overloadRounds.merge(
                            schedulerId, 1, Integer::sum);
                    if (rounds >= params.degradedRounds()
                            && !degradedSchedulers.getOrDefault(
                                    schedulerId, false)) {
                        degradedSchedulers.put(schedulerId, true);
                        lastDegradedChangeNanos.put(schedulerId, nowNanos);
                    }
                } else if (score <= averageScore
                        * (1.0 + params.degradedThreshold() / 2.0)) {
                    overloadRounds.remove(schedulerId);
                    // §14.3：降级解除是反向调整，冷却期内
                    // 抑制（降级触发本身立即生效）。无降级
                    // 记录时直接清。
                    if (degradedSchedulers.getOrDefault(schedulerId, false)
                            && nowNanos - lastDegradedChangeNanos
                                    .getOrDefault(schedulerId,
                                            Long.MIN_VALUE / 2)
                                    < params.policyCooldownNanos()) {
                        oscillationSuppressed.increment();
                    } else if (degradedSchedulers.remove(schedulerId) != null) {
                        lastDegradedChangeNanos.put(schedulerId, nowNanos);
                    }
                }
            }
        }

        final Map<Integer, SchedulerDirective> directives = new HashMap<>();
        for (final Map.Entry<Integer, SchedulerAggregate> entry
                : byScheduler.entrySet()) {
            final int schedulerId = entry.getKey();
            final SchedulerAggregate aggregate = entry.getValue();
            final boolean degraded =
                    degradedSchedulers.getOrDefault(schedulerId, false);
            long peerBacklog = 0L;
            boolean peerDegraded = false;
            for (final Map.Entry<Integer, SchedulerAggregate> peer
                    : byScheduler.entrySet()) {
                if (peer.getKey() == schedulerId) {
                    continue;
                }
                peerBacklog += peer.getValue().totalBacklog;
                peerDegraded |= degradedSchedulers.getOrDefault(
                        peer.getKey(), false);
            }
            final int effectiveStealMinDepth = peerDegraded
                    ? Math.max(1, params.stealMinDepth() / 2)
                    : params.stealMinDepth();
            // §14.3 窃取开关滞回 + 冷却：开启需对端积压
            // 达阈值，关闭需跌破阈值减滞回深度；开关
            // 翻转在冷却期内抑制（降级强制关闭除外，
            // 安全优先立即生效）。
            final boolean wasStealAllowed =
                    lastStealAllowed.getOrDefault(schedulerId, false);
            final int stealHysteresisDepth =
                    Math.max(1, effectiveStealMinDepth / 4);
            boolean stealAllowed = !degraded
                    && aggregate.totalBacklog < params.stealMinDepth()
                    && peerBacklog >= (wasStealAllowed
                            ? Math.max(1, effectiveStealMinDepth
                                    - stealHysteresisDepth)
                            : effectiveStealMinDepth);
            if (stealAllowed != wasStealAllowed && !degraded
                    && lastStealChangeNanos.containsKey(schedulerId)
                    && nowNanos - lastStealChangeNanos.get(schedulerId)
                            < params.policyCooldownNanos()) {
                oscillationSuppressed.increment();
                stealAllowed = wasStealAllowed;
            }
            if (stealAllowed != wasStealAllowed
                    || !lastStealChangeNanos.containsKey(schedulerId)) {
                lastStealAllowed.put(schedulerId, stealAllowed);
                if (stealAllowed != wasStealAllowed) {
                    lastStealChangeNanos.put(schedulerId, nowNanos);
                }
            }
            directives.put(schedulerId, new SchedulerDirective(
                    schedulerId, degraded, stealAllowed,
                    effectiveStealMinDepth, aggregate.loadScore,
                    aggregate.regionCount, aggregate.totalTickEmaNanos,
                    aggregate.totalBacklog));
        }

        // 再平衡指令：不均超阈值（或降级排空）时
        // 源=最忙、目标=最闲，否则本轮不迁移。
        int rebalanceSource = -1;
        int rebalanceTarget = -1;
        if (byScheduler.size() >= 2 && busiestId != idlestId
                && averageScore > 0) {
            final boolean degradedDrain =
                    degradedSchedulers.getOrDefault(busiestId, false)
                            && !degradedSchedulers.getOrDefault(idlestId, false)
                            && busiestScore > idlestScore;
            final boolean imbalanced =
                    busiestScore > averageScore * (1.0 + params.imbalanceThreshold())
                            && busiestScore - idlestScore
                            > averageScore * params.imbalanceThreshold();
            if (degradedDrain || imbalanced) {
                rebalanceSource = busiestId;
                rebalanceTarget = idlestId;
                // §14.3：同方向指令冷却期内不重复下发
                // （上一迁移尚未沉降），反方向指令冷却期
                // 内抑制（防来回迁），计数暴露。
                final boolean sameDirection =
                        rebalanceSource == lastRebalanceSource
                                && rebalanceTarget == lastRebalanceTarget;
                final boolean reverseDirection =
                        rebalanceSource == lastRebalanceTarget
                                && rebalanceTarget == lastRebalanceSource;
                if ((sameDirection || reverseDirection)
                        && nowNanos - lastRebalanceIssuedNanos
                                < params.policyCooldownNanos()) {
                    oscillationSuppressed.increment();
                    rebalanceSource = -1;
                    rebalanceTarget = -1;
                } else {
                    lastRebalanceSource = rebalanceSource;
                    lastRebalanceTarget = rebalanceTarget;
                    lastRebalanceIssuedNanos = nowNanos;
                }
            }
        }

        return new BudgetPlan(planGeneration.incrementAndGet(), nowNanos,
                frontier, frontier + params.maxSkewFrames(),
                drainScale, unbound, lowAdmitted,
                overloadedRatio, active, totalBacklog,
                directives, rebalanceSource, rebalanceTarget);
    }

    /** region 销毁：摘除骨架侧状态，不再计入 frontier。 */
    public void forgetRegion(final long regionId) {
        regions.remove(regionId);
    }

    /** 关停：清空全部 region 状态与健康迟滞状态。 */
    public void clear() {
        regions.clear();
        overloadRounds.clear();
        degradedSchedulers.clear();
        lastDegradedChangeNanos.clear();
        lastStealAllowed.clear();
        lastStealChangeNanos.clear();
        budgetLevel = 0;
        lastRebalanceSource = -1;
        lastRebalanceTarget = -1;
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
        // 调度器指令汇总（§13）：降级/可窃取调度器数与
        // 本轮再平衡源/目标（-1 = 不迁移）。phase EMA
        // 键已删：reportPhase 热路径不再做 EMA CAS，
        // 只保留 frame_phase_reports/violations。
        stats.put("frame_degraded_schedulers", current.schedulerDirectives()
                .values().stream().filter(SchedulerDirective::degraded).count());
        stats.put("frame_steal_allowed_schedulers", current.schedulerDirectives()
                .values().stream().filter(SchedulerDirective::stealAllowed).count());
        stats.put("frame_rebalance_source", current.rebalanceSourceSchedulerId());
        stats.put("frame_rebalance_target", current.rebalanceTargetSchedulerId());
        // §14 预防计数：报告合并/关键/过期丢弃、震荡
        // 抑制、异常通道与当前隔离 region 数
        stats.put("frame_reports_accepted", reportsAccepted.sum());
        stats.put("frame_reports_merged", reportsMerged.sum());
        stats.put("frame_reports_critical", reportsCritical.sum());
        stats.put("frame_stale_reports_dropped", staleReportsDropped.sum());
        stats.put("frame_stale_permits_dropped", stalePermitsDropped.sum());
        stats.put("frame_oscillation_suppressed",
                oscillationSuppressed.sum());
        stats.put("frame_budget_level", budgetLevel);
        stats.put("frame_exceptions_reported", exceptionsReported.sum());
        stats.put("frame_exception_isolations", exceptionIsolations.sum());
        final long now = nanoClock.getAsLong();
        stats.put("frame_isolated_regions", regions.values().stream()
                .filter(state -> now < state.isolatedUntilNanos).count());
        return stats;
    }
}
