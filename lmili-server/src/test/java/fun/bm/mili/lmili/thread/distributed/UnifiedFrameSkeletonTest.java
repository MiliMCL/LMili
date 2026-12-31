package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一调度顶层骨架契约（纯逻辑，假时钟）：帧许可最终
 * 预算（全局规模/积压加成/骨架判过载收紧）、每 tick
 * 只在 endFrame 上递一次（begin 用上一报告）、phase
 * 序校验、frontier/watermark 有界偏斜、活跃窗排除
 * 停滞 region、全局过载与背压反馈、计划过期失效
 * 开放，以及 §13 分工指令：按 home 分组的降级迟滞、
 * 窃取许可/阈值、再平衡源/目标。
 */
class UnifiedFrameSkeletonTest {

    private static final long MS = 1_000_000L;

    private static UnifiedFrameSkeleton.Params params() {
        // 帧 50ms、偏斜 4、计划 1s、活跃窗 5s、drain 基准 100、
        // 无绑定 2、逃生阀 20；旧构造兼容默认：过载阈值 40ms、
        // 过载 drain 上限 50%、不均 25%、降级 50%/3 轮、窃取 8
        return new UnifiedFrameSkeleton.Params(
                50 * MS, 4, 1_000 * MS, 5_000 * MS, 100, 2, 20);
    }

    private static UnifiedFrameSkeleton.Params params(int degradedRounds) {
        return new UnifiedFrameSkeleton.Params(
                50 * MS, 4, 1_000 * MS, 5_000 * MS, 100, 2, 20,
                40 * MS, true, 50, 0.25, 0.5, degradedRounds, 8, true);
    }

    /** 原始量报告：过载与否由骨架按 tick EMA 判定（50ms 过载、10ms 不过载）。 */
    private static UnifiedFrameSkeleton.RegionReport report(
            boolean overloaded, int backlog, long backpressureTotal) {
        return report(overloaded ? 50 * MS : 10 * MS, backlog,
                backpressureTotal, 0);
    }

    private static UnifiedFrameSkeleton.RegionReport report(
            long tickEmaNanos, int backlog, long backpressureTotal,
            int homeSchedulerId) {
        return new UnifiedFrameSkeleton.RegionReport(
                backlog, 0, 0, tickEmaNanos, backpressureTotal, homeSchedulerId);
    }

    /** 上递一份报告（模拟上一 tick 的 endFrame），供下一帧许可使用。 */
    private static void seedReport(UnifiedFrameSkeleton skeleton,
                                   long regionId,
                                   UnifiedFrameSkeleton.RegionReport report) {
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(regionId);
        skeleton.endFrame(permit, report);
    }

    private static void completeFrame(UnifiedFrameSkeleton skeleton,
                                      long regionId,
                                      UnifiedFrameSkeleton.RegionReport report) {
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(regionId);
        for (UnifiedFrameSkeleton.Phase phase : UnifiedFrameSkeleton.PHASE_ORDER) {
            permit.reportPhase(phase);
        }
        skeleton.endFrame(permit, report);
    }

    @Test
    void permitCarriesFrameBudgetAndWatermark() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(120 * MS); // 帧 2
        // 首帧无上一报告：基准预算、未过载、无窃取指令
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(1);
        assertEquals(2, permit.frameId);
        assertEquals(100, permit.drainBudget);
        assertEquals(2, permit.unboundClaimBudget);
        assertTrue(permit.lowTasksAdmitted);
        assertFalse(permit.overloaded);
        assertFalse(permit.stealAllowed);
        assertFalse(permit.schedulerDegraded);
        // 初始计划 frontier=0、偏斜 4 → 水位 4
        assertEquals(4, permit.commitWatermarkFrame);
        assertTrue(permit.commitAllowed(4));
        assertFalse(permit.commitAllowed(5));
        assertTrue(permit.commitAllowed(-1)); // 未打戳放行
    }

    @Test
    void beginFrameUsesLastEndFrameReportOnly() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 每 tick 只在 endFrame 上递一次：begin 不带报告，
        // 许可反映的是上一 tick 上递的原始量。
        seedReport(skeleton, 1, report(false, 0, 0));
        UnifiedFrameSkeleton.FramePermit normal = skeleton.beginFrame(1);
        assertFalse(normal.overloaded);
        assertEquals(100, normal.drainBudget);
        // 本 tick 结束上递过载原始量，下一帧许可才收紧
        skeleton.endFrame(normal, report(true, 0, 0));
        UnifiedFrameSkeleton.FramePermit tightened = skeleton.beginFrame(1);
        assertTrue(tightened.overloaded);
        assertEquals(50, tightened.drainBudget);
        assertEquals(0, tightened.unboundClaimBudget);
        assertFalse(tightened.lowTasksAdmitted);
        // 上递恢复后下一帧放行
        skeleton.endFrame(tightened, report(false, 0, 0));
        assertFalse(skeleton.beginFrame(1).overloaded);
    }

    @Test
    void skeletonJudgesOverloadFromTickEmaRawValue() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 阈值 40ms：39ms 不过载、41ms 过载，region 只报原始值
        seedReport(skeleton, 1, report(39 * MS, 0, 0, 0));
        seedReport(skeleton, 2, report(41 * MS, 0, 0, 0));
        assertFalse(skeleton.beginFrame(1).overloaded);
        UnifiedFrameSkeleton.FramePermit overloaded = skeleton.beginFrame(2);
        assertTrue(overloaded.overloaded);
        assertEquals(50, overloaded.drainBudget);
        assertTrue(skeleton.isOverloaded(report(41 * MS, 0, 0, 0)));
        assertFalse(skeleton.isOverloaded(report(40 * MS, 0, 0, 0)));
    }

    @Test
    void backlogBonusAndOverloadTightening() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 积压 >=256：drain 加成 2 倍
        seedReport(skeleton, 1, report(false, 300, 0));
        assertEquals(200, skeleton.beginFrame(1).drainBudget);
        // 过载：drain 上限 50%、无绑定 0、LOW 不准入（最终预算）
        seedReport(skeleton, 2, report(true, 0, 0));
        UnifiedFrameSkeleton.FramePermit overloaded = skeleton.beginFrame(2);
        assertEquals(50, overloaded.drainBudget);
        assertEquals(0, overloaded.unboundClaimBudget);
        assertFalse(overloaded.lowTasksAdmitted);
    }

    @Test
    void phaseOrderViolationCountedNotBlocking() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(1);
        permit.reportPhase(UnifiedFrameSkeleton.Phase.CHUNK); // 跳过 COMMIT
        permit.reportPhase(UnifiedFrameSkeleton.Phase.ENTITY);
        permit.reportPhase(UnifiedFrameSkeleton.Phase.BLOCK_ENTITY);
        assertEquals(1L, skeleton.getStats().get("frame_phase_violations"));
        assertEquals(3L, skeleton.getStats().get("frame_phase_reports"));
        // phase EMA 已删（热路径无 CAS），stats 无 ema 键
        assertFalse(skeleton.getStats().containsKey("frame_phase_commit_ema_nanos"));
    }

    @Test
    void frontierIsMinCompletedFrameOfActiveRegions() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(500 * MS); // 帧 10
        completeFrame(skeleton, 1, report(false, 0, 0));
        clock.set(400 * MS); // region 2 慢一帧（帧 8 完成）
        completeFrame(skeleton, 2, report(false, 0, 0));
        clock.set(500 * MS);
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(8, plan.frontierFrame());
        assertEquals(12, plan.watermarkFrame()); // frontier + 偏斜 4
        assertEquals(2, plan.activeRegions());
    }

    @Test
    void staleRegionExcludedFromFrontier() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(100 * MS); // 帧 2
        completeFrame(skeleton, 1, report(false, 0, 0));
        // 6 秒后 region 1 已超活跃窗，region 2 在帧 122 完成
        clock.set(6_100 * MS);
        completeFrame(skeleton, 2, report(false, 0, 0));
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(122, plan.frontierFrame());
        assertEquals(1, plan.activeRegions());
    }

    @Test
    void globalOverloadTightensNextPlanBudgets() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(100 * MS);
        completeFrame(skeleton, 1, report(true, 0, 0));
        completeFrame(skeleton, 2, report(true, 0, 0));
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(1.0, plan.overloadedRatio());
        assertEquals(50, plan.drainScalePercent());
        assertEquals(0, plan.unboundBudget());
        assertFalse(plan.lowAdmitted());
        // 下一帧许可吃到收紧后的计划
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(3);
        assertEquals(50, permit.drainBudget);
        assertEquals(0, permit.unboundClaimBudget);
        assertFalse(permit.lowTasksAdmitted);
        assertEquals(plan.generation(), permit.planGeneration);
    }

    @Test
    void backpressureFeedbackPausesUnboundClaims() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(100 * MS);
        completeFrame(skeleton, 1, report(false, 0, 0)); // 基线
        completeFrame(skeleton, 1, report(false, 0, 7)); // 背压增量 7
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(0, plan.unboundBudget());
        assertEquals(75, plan.drainScalePercent());
        // §14.3 冷却：背压窗口已消费，但预算放松是反向
        // 调整，冷却期内抑制并计数
        UnifiedFrameSkeleton.BudgetPlan suppressed =
                skeleton.recomputePlanNow();
        assertEquals(75, suppressed.drainScalePercent());
        assertTrue((Long) skeleton.getStats()
                .get("frame_oscillation_suppressed") >= 1L);
        // 冷却过后恢复
        clock.set(3_200 * MS);
        UnifiedFrameSkeleton.BudgetPlan next = skeleton.recomputePlanNow();
        assertEquals(2, next.unboundBudget());
        assertEquals(100, next.drainScalePercent());
    }

    @Test
    void stalePlanWatermarkFailsOpen() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 计划在 t=0 计算；6 秒后（超活跃窗 5s）发许可，
        // 水位失效开放到当前帧 + 偏斜，不扣住 commit。
        clock.set(6_000 * MS); // 帧 120
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(1);
        assertEquals(124, permit.commitWatermarkFrame);
        assertEquals(1L, skeleton.getStats().get("frame_stale_plan_permits"));
    }

    @Test
    void planRecomputeIsIntervalGated() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        clock.set(500 * MS); // 距初始计划 500ms < 1s 间隔
        completeFrame(skeleton, 1, report(false, 0, 0));
        assertEquals(0L, skeleton.getStats().get("frame_plans_computed"));
        clock.set(1_500 * MS); // 超间隔，endFrame 机会式重算
        completeFrame(skeleton, 1, report(false, 0, 0));
        assertEquals(1L, skeleton.getStats().get("frame_plans_computed"));
    }

    @Test
    void stealDirectiveFromGroupedBacklog() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // home 0 无积压、home 1 积压 100（≥窃取阈值 8）
        seedReport(skeleton, 1, report(10 * MS, 0, 0, 0));
        seedReport(skeleton, 2, report(10 * MS, 100, 0, 1));
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        UnifiedFrameSkeleton.SchedulerDirective idle =
                plan.schedulerDirectives().get(0);
        UnifiedFrameSkeleton.SchedulerDirective busy =
                plan.schedulerDirectives().get(1);
        assertTrue(idle.stealAllowed(), "idle scheduler may steal from backlog peer");
        assertEquals(8, idle.stealMinDepth());
        assertFalse(idle.degraded());
        assertFalse(busy.stealAllowed(), "backlogged scheduler does not steal");
        // 负载接近（积压折算远小于 tick EMA）：不触发再平衡
        assertEquals(-1, plan.rebalanceSourceSchedulerId());
        assertEquals(-1, plan.rebalanceTargetSchedulerId());
        // 指令经帧许可下发到 home 0 的 region
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(1);
        assertTrue(permit.stealAllowed);
        assertEquals(8, permit.stealMinDepth);
        assertFalse(permit.schedulerDegraded);
        // 对端无积压时关闭窃取（§14.3 开关翻转冷却过后）
        clock.set(3_200 * MS);
        seedReport(skeleton, 2, report(10 * MS, 0, 0, 1));
        UnifiedFrameSkeleton.BudgetPlan balanced = skeleton.recomputePlanNow();
        assertFalse(balanced.schedulerDirectives().get(0).stealAllowed());
    }

    @Test
    void degradedHysteresisAndStealThresholdHalved() {
        AtomicLong clock = new AtomicLong(0);
        // 降级需连续 2 轮：home 0 tick EMA 100ms + 积压 5，
        // home 1 tick EMA 10ms 无积压
        UnifiedFrameSkeleton skeleton =
                new UnifiedFrameSkeleton(params(2), clock::get);
        seedReport(skeleton, 1, report(100 * MS, 5, 0, 0));
        seedReport(skeleton, 2, report(10 * MS, 0, 0, 1));

        UnifiedFrameSkeleton.BudgetPlan first = skeleton.recomputePlanNow();
        assertFalse(first.schedulerDirectives().get(0).degraded(),
                "one overloaded round is not yet degraded");
        // 对端未降级：积压 5 < 阈值 8，不开启窃取
        assertFalse(first.schedulerDirectives().get(1).stealAllowed());
        assertEquals(8, first.schedulerDirectives().get(1).stealMinDepth());

        UnifiedFrameSkeleton.BudgetPlan second = skeleton.recomputePlanNow();
        assertTrue(second.schedulerDirectives().get(0).degraded(),
                "sustained overload degrades scheduler");
        assertFalse(second.schedulerDirectives().get(0).stealAllowed(),
                "degraded scheduler does not steal");
        // 对端降级：窃取阈值减半（8→4），积压 5 达阈值开启
        assertTrue(second.schedulerDirectives().get(1).stealAllowed());
        assertEquals(4, second.schedulerDirectives().get(1).stealMinDepth());
        // 降级状态经许可下发
        assertTrue(skeleton.beginFrame(1).schedulerDegraded);
        assertEquals(1L, skeleton.getStats().get("frame_degraded_schedulers"));

        // 负载回落：冷却期内降级解除被抑制（§14.3），
        // 冷却过后解除（迟滞恢复阈值不变）
        seedReport(skeleton, 1, report(10 * MS, 0, 0, 0));
        assertTrue(skeleton.recomputePlanNow()
                .schedulerDirectives().get(0).degraded(),
                "degraded recovery suppressed within cooldown");
        clock.set(3_200 * MS);
        seedReport(skeleton, 1, report(10 * MS, 0, 0, 0));
        UnifiedFrameSkeleton.BudgetPlan recovered = skeleton.recomputePlanNow();
        assertFalse(recovered.schedulerDirectives().get(0).degraded());
    }

    @Test
    void rebalanceDirectivePicksBusiestToIdlest() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // home 0 tick EMA 和 100ms、home 1 10ms：不均超 25% 阈值
        seedReport(skeleton, 1, report(100 * MS, 0, 0, 0));
        seedReport(skeleton, 2, report(10 * MS, 0, 0, 1));
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(0, plan.rebalanceSourceSchedulerId());
        assertEquals(1, plan.rebalanceTargetSchedulerId());
        assertEquals(0, skeleton.getStats().get("frame_rebalance_source"));
        assertEquals(1, skeleton.getStats().get("frame_rebalance_target"));

        // 均衡时不下迁移指令
        seedReport(skeleton, 1, report(10 * MS, 0, 0, 0));
        UnifiedFrameSkeleton.BudgetPlan balanced = skeleton.recomputePlanNow();
        assertEquals(-1, balanced.rebalanceSourceSchedulerId());
        assertEquals(-1, balanced.rebalanceTargetSchedulerId());
    }

    @Test
    void nonCriticalReportsMergedCriticalImmediate() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 首份报告关键（建基线）
        seedReport(skeleton, 1, report(false, 10, 0));
        // 窗口内两份非关键报告合并，不替换已接受报告
        clock.set(50 * MS);
        seedReport(skeleton, 1, report(false, 20, 0));
        clock.set(100 * MS);
        seedReport(skeleton, 1, report(false, 30, 0));
        assertEquals(2L, skeleton.getStats().get("frame_reports_merged"));
        assertEquals(1L, skeleton.getStats().get("frame_reports_accepted"));
        // 过载翻转是关键报告：立即接受，下一帧许可收紧
        clock.set(120 * MS);
        seedReport(skeleton, 1, report(true, 30, 0));
        assertTrue(skeleton.beginFrame(1).overloaded);
        assertTrue((Long) skeleton.getStats()
                .get("frame_reports_critical") >= 2L);
        // 合并的积压在计划重算时 flush（取 max 不低估）
        UnifiedFrameSkeleton.BudgetPlan plan = skeleton.recomputePlanNow();
        assertEquals(30, plan.totalBacklog());
    }

    @Test
    void staleReportSeqAndStalePermitDropped() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        UnifiedFrameSkeleton.RegionReport seq5 =
                new UnifiedFrameSkeleton.RegionReport(
                        0, 0, 0, 50 * MS, 0L, 0, 5L, 0L);
        UnifiedFrameSkeleton.FramePermit first = skeleton.beginFrame(1);
        skeleton.endFrame(first, seq5);
        assertTrue(skeleton.beginFrame(1).overloaded);
        // 旧序号报告（seq 3 < 5）丢弃，不覆盖过载状态
        UnifiedFrameSkeleton.FramePermit second = skeleton.beginFrame(1);
        skeleton.endFrame(second, new UnifiedFrameSkeleton.RegionReport(
                0, 0, 0, 10 * MS, 0L, 0, 3L, 0L));
        assertEquals(1L, skeleton.getStats()
                .get("frame_stale_reports_dropped"));
        assertTrue(skeleton.beginFrame(1).overloaded);
        // 旧许可迟到上递丢弃
        skeleton.endFrame(first, new UnifiedFrameSkeleton.RegionReport(
                0, 0, 0, 10 * MS, 0L, 0, 9L, 0L));
        assertEquals(1L, skeleton.getStats()
                .get("frame_stale_permits_dropped"));
        assertTrue(skeleton.beginFrame(1).overloaded);
    }

    @Test
    void exceptionChannelIsolatesAndExpires() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        seedReport(skeleton, 1, report(false, 0, 0));
        // 异常不合并：同窗口连续 3 次立即计数并触发隔离
        assertFalse(skeleton.reportException(1,
                UnifiedFrameSkeleton.ExceptionKind.PHASE));
        assertFalse(skeleton.reportException(1,
                UnifiedFrameSkeleton.ExceptionKind.MAILBOX_COMMIT));
        assertTrue(skeleton.reportException(1,
                UnifiedFrameSkeleton.ExceptionKind.LOCAL_TASK));
        assertEquals(3L, skeleton.getStats()
                .get("frame_exceptions_reported"));
        assertEquals(1L, skeleton.getStats()
                .get("frame_exception_isolations"));
        assertTrue(skeleton.isRegionIsolated(1));
        UnifiedFrameSkeleton.FramePermit isolated = skeleton.beginFrame(1);
        assertTrue(isolated.regionIsolated);
        assertEquals(0, isolated.unboundClaimBudget);
        assertFalse(isolated.lowTasksAdmitted);
        assertFalse(isolated.stealAllowed);
        assertTrue(isolated.drainBudget <= 16);
        // 隔离到期自动解除
        clock.set(31_000 * MS);
        assertFalse(skeleton.isRegionIsolated(1));
        assertFalse(skeleton.beginFrame(1).regionIsolated);
    }

    @Test
    void rebalanceRepeatSuppressedWithinCooldown() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        seedReport(skeleton, 1, report(100 * MS, 0, 0, 0));
        seedReport(skeleton, 2, report(10 * MS, 0, 0, 1));
        UnifiedFrameSkeleton.BudgetPlan first = skeleton.recomputePlanNow();
        assertEquals(0, first.rebalanceSourceSchedulerId());
        // 同方向指令冷却期内不重复下发
        UnifiedFrameSkeleton.BudgetPlan repeat = skeleton.recomputePlanNow();
        assertEquals(-1, repeat.rebalanceSourceSchedulerId());
        assertTrue((Long) skeleton.getStats()
                .get("frame_oscillation_suppressed") >= 1L);
        // 冷却过后可再次下发
        clock.set(3_200 * MS);
        seedReport(skeleton, 1, report(100 * MS, 0, 0, 0));
        seedReport(skeleton, 2, report(10 * MS, 0, 0, 1));
        assertEquals(0, skeleton.recomputePlanNow()
                .rebalanceSourceSchedulerId());
    }
}
