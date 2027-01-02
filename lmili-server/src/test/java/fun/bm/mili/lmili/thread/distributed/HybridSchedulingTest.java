package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * hybrid 模式契约：统一顶层骨架发帧许可、分布式底层
 * 自治执行并每 tick 上递一次；commit 水位门有界偏斜
 * + 逃生阀；许可最终 drain 预算与 LOW 准入真实生效；
 * §13 分工指令（窃取许可领取、降级写回、再平衡迁移
 * 执行）经目录应用到组件；phase 本体顺序与纯
 * distributed 一致。
 */
class HybridSchedulingTest {

    private static final long MS = 1_000_000L;

    private static GlobalLoadCoordinator.Params coordinatorParams() {
        return new GlobalLoadCoordinator.Params(
                1_000_000L, 0.25, 4, 0L, 60_000_000_000L);
    }

    private static UnifiedFrameSkeleton skeleton(AtomicLong clock,
                                                 long maxSkewFrames,
                                                 int forceAgeEpochs) {
        return new UnifiedFrameSkeleton(new UnifiedFrameSkeleton.Params(
                50 * MS, maxSkewFrames, 1_000 * MS, 5_000 * MS,
                100, 2, forceAgeEpochs), clock::get);
    }

    private static RegionDirectory directory(UnifiedFrameSkeleton skeleton) {
        return new RegionDirectory(2, 4096, 2, coordinatorParams(), skeleton);
    }

    @Test
    void hybridTickRunsPhasesInOrderAndReportsFrame() {
        AtomicLong clock = new AtomicLong(0);
        RegionDirectory dir = directory(skeleton(clock, 4, 20));
        List<String> log = new ArrayList<>();
        dir.executeHybridTick(1,
                () -> log.add("chunk"),
                () -> log.add("entity"),
                () -> log.add("be"));
        assertEquals(List.of("chunk", "entity", "be"), log);
        assertEquals(1L, dir.getStats().get("frame_issued"));
        assertEquals(1L, dir.getStats().get("frame_completed"));
        assertEquals(4L, dir.getStats().get("frame_phase_reports"));
        assertEquals(0L, dir.getStats().get("frame_phase_violations"));
    }

    @Test
    void commitGateHoldsUntilWatermarkAdvances() {
        AtomicLong clock = new AtomicLong(0);
        // 偏斜 0：水位 = frontier，慢 region 直接决定 commit 时机
        UnifiedFrameSkeleton skeleton = skeleton(clock, 0, 20);
        RegionDirectory dir = directory(skeleton);
        AtomicInteger runs = new AtomicInteger();

        // region 2 在帧 0 完成一帧，frontier=0
        clock.set(0);
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        skeleton.recomputePlanNow();
        assertEquals(0, skeleton.currentPlan().watermarkFrame());

        // 快 region 1 在帧 10 投递跨区消息（源帧戳=10 > 水位 0）
        clock.set(500 * MS);
        RegionLocalScheduler source = dir.getOrCreate(1);
        RegionMessage message = source.newMessage(2,
                RegionMessage.Kind.CROSS_REGION_TASK, "gated",
                runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, dir.routePrepare(message));
        assertEquals(10, message.sourceFrame());

        // region 2 下一 tick：水位仍 0，消息被门扣住不 commit
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(0, runs.get());
        assertEquals(1L, dir.getStats().get("distributed_commit_gate_held"));

        // region 2 追上到帧 10 并重算计划，水位=10 后放行
        clock.set(500 * MS);
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        skeleton.recomputePlanNow();
        assertEquals(10, skeleton.currentPlan().watermarkFrame());
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(1, runs.get());
    }

    @Test
    void commitGateForceAgeEscapeValve() {
        AtomicLong clock = new AtomicLong(0);
        // 偏斜 0、逃生阀 2 epoch：水位永远追不上时强制放行
        UnifiedFrameSkeleton skeleton = skeleton(clock, 0, 2);
        RegionDirectory dir = directory(skeleton);
        AtomicInteger runs = new AtomicInteger();
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        skeleton.recomputePlanNow();

        clock.set(500 * MS); // 源帧 10，水位 0
        RegionMessage message = dir.getOrCreate(1).newMessage(2,
                RegionMessage.Kind.CROSS_REGION_TASK, "forced",
                runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, dir.routePrepare(message));

        // 等待 epoch 1、2 被扣住，第 3 个 tick 超逃生阀放行
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(0, runs.get());
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(1, runs.get());
        assertEquals(1L, dir.getStats().get("distributed_commit_gate_forced"));
    }

    @Test
    void permitDrainBudgetCapsMailboxCommit() {
        AtomicLong clock = new AtomicLong(0);
        // drain 基准 1：每帧至多 commit 1 条
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(
                new UnifiedFrameSkeleton.Params(
                        50 * MS, 4, 1_000 * MS, 5_000 * MS, 1, 0, 20),
                clock::get);
        RegionDirectory dir = directory(skeleton);
        AtomicInteger runs = new AtomicInteger();
        RegionLocalScheduler source = dir.getOrCreate(1);
        for (int i = 0; i < 3; i++) {
            assertEquals(RegionMessage.PrepareResult.ACCEPTED,
                    dir.routePrepare(source.newMessage(2,
                            RegionMessage.Kind.CROSS_REGION_TASK, "m" + i,
                            runs::incrementAndGet)));
        }
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(1, runs.get());
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        dir.executeHybridTick(2, () -> { }, () -> { }, () -> { });
        assertEquals(3, runs.get());
    }

    @Test
    void lowTasksDeferredWhenSkeletonTightens() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = skeleton(clock, 4, 20);
        RegionDirectory dir = directory(skeleton);
        // 全局过载计划：只上递 tick EMA 原始量（50ms > 40ms
        // 阈值），骨架判过载后 LOW 不准入
        UnifiedFrameSkeleton.RegionReport overloaded =
                new UnifiedFrameSkeleton.RegionReport(
                        0, 0, 0, 50 * MS, 0L, 0);
        UnifiedFrameSkeleton.FramePermit p1 = skeleton.beginFrame(9);
        skeleton.endFrame(p1, overloaded);
        skeleton.recomputePlanNow();
        assertTrue(!skeleton.currentPlan().lowAdmitted());

        AtomicInteger lowRuns = new AtomicInteger();
        RegionLocalScheduler unit = dir.getOrCreate(1);
        assertTrue(unit.submitLocal(RegionLocalScheduler.LocalPriority.LOW,
                lowRuns::incrementAndGet));
        dir.executeHybridTick(1, () -> { }, () -> { }, () -> { });
        assertEquals(0, lowRuns.get());
        // LOW 任务仍在 B 层队列延期（不丢弃），骨架放行后执行
        assertEquals(1, dir.getStats().get("task_queue_depth"));
    }

    @Test
    void stealDirectiveFromSkeletonDrivesUnboundClaim() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = skeleton(clock, 4, 20);
        RegionDirectory dir = directory(skeleton);
        dir.getOrCreate(1); // home 调度器 0
        dir.getOrCreate(2); // home 调度器 1
        // 上递分组数据：home 0 无积压、home 1 积压 100，
        // 骨架计划给 home 0 下窃取许可
        UnifiedFrameSkeleton.FramePermit seed0 = skeleton.beginFrame(101);
        skeleton.endFrame(seed0, new UnifiedFrameSkeleton.RegionReport(
                0, 0, 0, 10 * MS, 0L, 0));
        UnifiedFrameSkeleton.FramePermit seed1 = skeleton.beginFrame(102);
        skeleton.endFrame(seed1, new UnifiedFrameSkeleton.RegionReport(
                100, 0, 0, 10 * MS, 0L, 1));
        skeleton.recomputePlanNow();
        assertTrue(skeleton.currentPlan().schedulerDirectives()
                .get(0).stealAllowed());

        // region 1 先 tick 一帧上递 home，下一帧许可才带指令
        dir.executeHybridTick(1, () -> { }, () -> { }, () -> { });
        AtomicInteger runs = new AtomicInteger();
        assertTrue(dir.autonomousSchedulers().get(1).submitUnboundTask(
                DistributedTaskQueue.Priority.NORMAL, runs::incrementAndGet));
        // 按骨架窃取指令领取对端无绑定任务（不扫 peer view）
        dir.executeHybridTick(1, () -> { }, () -> { }, () -> { });
        assertEquals(1, runs.get());
        assertEquals(1L, dir.getStats().get("task_stolen"));
    }

    @Test
    void planRecomputeAppliesDegradedWriteback() {
        AtomicLong clock = new AtomicLong(0);
        // 降级 1 轮即触发，便于验证目录应用指令
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(
                new UnifiedFrameSkeleton.Params(
                        50 * MS, 4, 1_000 * MS, 5_000 * MS, 100, 2, 20,
                        40 * MS, true, 50, 0.25, 0.5, 1, 8, true),
                clock::get);
        RegionDirectory dir = directory(skeleton);
        // 上递分组数据：home 0 负载远超 home 1
        UnifiedFrameSkeleton.FramePermit seed0 = skeleton.beginFrame(101);
        skeleton.endFrame(seed0, new UnifiedFrameSkeleton.RegionReport(
                0, 0, 0, 100 * MS, 0L, 0));
        UnifiedFrameSkeleton.FramePermit seed1 = skeleton.beginFrame(102);
        skeleton.endFrame(seed1, new UnifiedFrameSkeleton.RegionReport(
                0, 0, 0, 10 * MS, 0L, 1));
        assertFalse(dir.autonomousSchedulers().get(0).isDegraded());

        // 超过计划间隔后 hybrid tick 的 endFrame 重算计划，
        // 目录把降级状态写回自治调度器
        clock.set(1_100 * MS);
        dir.executeHybridTick(1, () -> { }, () -> { }, () -> { });
        assertTrue(dir.autonomousSchedulers().get(0).isDegraded(),
                "skeleton degraded directive written back to scheduler");
        assertFalse(dir.autonomousSchedulers().get(1).isDegraded());
    }

    @Test
    void migrateBestExecutesRebalanceDirectiveWithoutBroadcast() {
        AtomicLong clock = new AtomicLong(0);
        RegionDirectory dir = directory(skeleton(clock, 4, 20));
        dir.getOrCreate(1); // 调度器 0
        dir.getOrCreate(2); // 调度器 1
        assertEquals(0, dir.autonomousSchedulerOf(1).schedulerId);
        // 骨架指令源 0 → 目标 1：C 层只选候选并迁移，
        // 不做 exchangeLoads 广播（peer view 仍为空）
        assertTrue(dir.coordinator().migrateBest(0, 1, System.nanoTime()));
        assertEquals(1, dir.autonomousSchedulerOf(1).schedulerId);
        assertTrue(dir.autonomousSchedulers().get(0).peerLoads().isEmpty());
        // 无效源/目标与同源目标不迁移
        assertFalse(dir.coordinator().migrateBest(1, 1, System.nanoTime()));
        assertFalse(dir.coordinator().migrateBest(9, 1, System.nanoTime()));
    }

    @Test
    void phaseExceptionReportedViaIndependentChannelAndIsolates() {
        AtomicLong clock = new AtomicLong(0);
        // 异常阈值 1：一次 phase 异常即隔离
        UnifiedFrameSkeleton skeleton = new UnifiedFrameSkeleton(
                new UnifiedFrameSkeleton.Params(
                        50 * MS, 4, 1_000 * MS, 5_000 * MS, 100, 2, 20,
                        40 * MS, true, 50, 0.25, 0.5, 3, 8, true,
                        200 * MS, 1L, 3_000 * MS, 0.07,
                        1, 10_000 * MS, 30_000 * MS),
                clock::get);
        RegionDirectory dir = directory(skeleton);
        // phase 异常原样向上抛，同时经独立通道上递骨架
        assertThrows(IllegalStateException.class, () ->
                dir.executeHybridTick(1,
                        () -> { throw new IllegalStateException("boom"); },
                        () -> { }, () -> { }));
        assertEquals(1L, dir.getStats().get("frame_exceptions_reported"));
        assertTrue(skeleton.isRegionIsolated(1));
        // 下一帧许可带隔离收紧，phase 本体照常执行
        AtomicInteger runs = new AtomicInteger();
        dir.executeHybridTick(1, runs::incrementAndGet,
                () -> { }, () -> { });
        assertEquals(1, runs.get());
        assertEquals(1L, dir.getStats().get("frame_isolated_regions"));
    }

    @Test
    void stalePermitRejectedByRegionUnit() {
        AtomicLong clock = new AtomicLong(0);
        UnifiedFrameSkeleton skeleton = skeleton(clock, 4, 20);
        RegionDirectory dir = directory(skeleton);
        RegionLocalScheduler unit = dir.getOrCreate(1);
        UnifiedFrameSkeleton.FramePermit permit = skeleton.beginFrame(1);
        AtomicInteger runs = new AtomicInteger();
        unit.executeTickPhases(runs::incrementAndGet,
                () -> { }, () -> { }, dir, permit);
        // 同一许可重复使用：过期拒绝（phase 照常跑，
        // 不按旧许可预算执行），计数暴露
        unit.executeTickPhases(runs::incrementAndGet,
                () -> { }, () -> { }, dir, permit);
        assertEquals(2, runs.get());
        assertEquals(1L, dir.getStats()
                .get("distributed_stale_permits_rejected"));
        // 报告带单调序号与所依据计划代号
        UnifiedFrameSkeleton.RegionReport report =
                unit.coordinationSnapshot();
        assertTrue(report.reportSeq() > 0);
        assertEquals(permit.planGeneration,
                report.basedOnPlanGeneration());
    }
}
