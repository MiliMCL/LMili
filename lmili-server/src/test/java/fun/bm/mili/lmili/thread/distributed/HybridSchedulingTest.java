package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * hybrid 模式契约：统一顶层骨架发帧许可、分布式底层
 * 自治执行并上报；commit 水位门有界偏斜 + 逃生阀；
 * 许可 drain 预算上限与 LOW 准入真实生效；phase 本体
 * 顺序与纯 distributed 一致。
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
        // 全局过载计划：LOW 不准入
        UnifiedFrameSkeleton.RegionReport overloaded =
                new UnifiedFrameSkeleton.RegionReport(
                        0, 0, 0, true, 0L, 0L, 0L, 0L, 0L);
        UnifiedFrameSkeleton.FramePermit p1 = skeleton.beginFrame(9, overloaded);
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
}
