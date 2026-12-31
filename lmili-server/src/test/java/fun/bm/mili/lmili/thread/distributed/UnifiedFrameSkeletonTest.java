package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一调度顶层骨架契约（纯逻辑，假时钟）：帧许可预算
 * （全局规模/积压加成/过载收紧）、phase 序校验、
 * frontier/watermark 有界偏斜、活跃窗排除停滞 region、
 * 全局过载与背压反馈到下一周期预算、计划过期失效开放。
 */
class UnifiedFrameSkeletonTest {

    private static final long MS = 1_000_000L;

    private static UnifiedFrameSkeleton.Params params() {
        // 帧 50ms、偏斜 4、计划 1s、活跃窗 5s、drain 基准 100、无绑定 2、逃生阀 20
        return new UnifiedFrameSkeleton.Params(
                50 * MS, 4, 1_000 * MS, 5_000 * MS, 100, 2, 20);
    }

    private static UnifiedFrameSkeleton.RegionReport report(
            boolean overloaded, int backlog, long backpressureTotal) {
        return new UnifiedFrameSkeleton.RegionReport(
                backlog, 0, 0, overloaded, 0L, 0L, backpressureTotal, 0L, 0L);
    }

    private static void completeFrame(UnifiedFrameSkeleton skeleton,
                                      long regionId,
                                      UnifiedFrameSkeleton.RegionReport report) {
        UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(regionId, report);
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
        UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(1, report(false, 0, 0));
        assertEquals(2, permit.frameId);
        assertEquals(100, permit.drainBudget);
        assertEquals(2, permit.unboundClaimBudget);
        assertTrue(permit.lowTasksAdmitted);
        // 初始计划 frontier=0、偏斜 4 → 水位 4
        assertEquals(4, permit.commitWatermarkFrame);
        assertTrue(permit.commitAllowed(4));
        assertFalse(permit.commitAllowed(5));
        assertTrue(permit.commitAllowed(-1)); // 未打戳放行
    }

    @Test
    void backlogBonusAndOverloadTightening() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        // 积压 >=256：drain 加成 2 倍
        assertEquals(200, skeleton.beginFrame(1, report(false, 300, 0)).drainBudget);
        // 过载：drain 减半、无绑定 0、LOW 不准入
        UnifiedFrameSkeleton.FramePermit overloaded =
                skeleton.beginFrame(2, report(true, 0, 0));
        assertEquals(50, overloaded.drainBudget);
        assertEquals(0, overloaded.unboundClaimBudget);
        assertFalse(overloaded.lowTasksAdmitted);
    }

    @Test
    void phaseOrderViolationCountedNotBlocking() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(params(), clock::get);
        UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(1, report(false, 0, 0));
        permit.reportPhase(UnifiedFrameSkeleton.Phase.CHUNK); // 跳过 COMMIT
        permit.reportPhase(UnifiedFrameSkeleton.Phase.ENTITY);
        permit.reportPhase(UnifiedFrameSkeleton.Phase.BLOCK_ENTITY);
        assertEquals(1L, skeleton.getStats().get("frame_phase_violations"));
        assertEquals(3L, skeleton.getStats().get("frame_phase_reports"));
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
        UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(3, report(false, 0, 0));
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
        // 背压窗口已消费：下一计划恢复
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
        UnifiedFrameSkeleton.FramePermit permit =
                skeleton.beginFrame(1, report(false, 0, 0));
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
}
