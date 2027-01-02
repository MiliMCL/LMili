package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 补充功能契约（文档 §10）：过载自适应预算、截止时间调度、
 * 调度器健康熔断、跨 region 转移协议。纯逻辑，无 Minecraft 依赖。
 */
class DistributedFeaturesTest {

    private static RegionDirectory directory(int schedulers) {
        return new RegionDirectory(schedulers, 4096, 2,
                new GlobalLoadCoordinator.Params(
                        1_000_000L, 0.25, 4, 0L, 60_000_000_000L,
                        true, 0.5, 2));
    }

    private static void tick(RegionDirectory dir, long regionId) {
        dir.getOrCreate(regionId).executeTickPhases(
                () -> { }, () -> { }, () -> { }, dir);
        dir.afterRegionTick(regionId);
    }

    private static Runnable busyMillis(long millis) {
        return () -> {
            long end = System.nanoTime() + millis * 1_000_000L;
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
        };
    }

    @Test
    void overloadDefersLowTasksAndShrinksBudget() {
        RegionDirectory dir = directory(1);
        RegionLocalScheduler region = dir.getOrCreate(1);
        region.configureOverload(true, 1_000_000L, 25);
        // 慢 tick 建立 EMA > 预算
        region.executeTickPhases(busyMillis(5), () -> { }, () -> { }, dir);
        assertTrue(region.isOverloaded());
        assertTrue(region.effectiveDrainBudget() < 1024);

        List<String> ran = new ArrayList<>();
        region.submitLocal(RegionLocalScheduler.LocalPriority.LOW,
                () -> ran.add("low"));
        region.submitLocal(RegionLocalScheduler.LocalPriority.HIGH,
                () -> ran.add("high"));
        tick(dir, 1);
        assertEquals(List.of("high"), ran, "LOW deferred while overloaded");

        region.configureOverload(true, 60_000_000_000L, 25);
        tick(dir, 1);
        assertEquals(List.of("high", "low"), ran,
                "LOW runs after overload clears, not dropped");
    }

    @Test
    void deadlineUrgentFirstAndExpiredAborted() {
        DistributedTaskQueue queue = new DistributedTaskQueue(64);
        queue.setDeadlinePolicy(true, 10_000_000L);
        List<String> ran = new ArrayList<>();
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0L,
                DistributedTaskQueue.Priority.HIGH, () -> ran.add("normal"));
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0L,
                DistributedTaskQueue.Priority.LOW,
                System.nanoTime() + 5_000_000L, () -> ran.add("deadline"));
        DistributedTaskQueue.Claim claim = queue.claimNext("w", 0,
                DistributedTaskQueue.UNBOUND_REGION, true, false, 8);
        claim.execute();
        assertEquals(List.of("deadline"), ran,
                "urgent deadline beats priority (EDF)");

        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0L,
                DistributedTaskQueue.Priority.HIGH,
                System.nanoTime() - 1_000_000L, () -> ran.add("expired"));
        DistributedTaskQueue.Claim next = queue.claimNext("w", 0,
                DistributedTaskQueue.UNBOUND_REGION, true, false, 8);
        next.execute();
        assertEquals(List.of("deadline", "normal"), ran,
                "expired task aborted, never executed");
        assertEquals(1L, queue.getStats().get("task_deadline_expired"));
        assertEquals(1L, queue.getStats().get("task_deadline_met"));
    }

    @Test
    void healthCircuitBreakerDegradesAndStopsAssignment() {
        RegionDirectory dir = directory(2);
        dir.getOrCreate(1);
        dir.getOrCreate(2);
        AutonomousScheduler owner1 = dir.autonomousSchedulerOf(1);
        // region 1 慢 tick 拉高其调度器负载分
        dir.getOrCreate(1).executeTickPhases(
                busyMillis(10), () -> { }, () -> { }, dir);
        dir.coordinator().exchangeLoads();
        dir.coordinator().exchangeLoads();
        assertTrue(owner1.isDegraded(), "sustained overload degrades scheduler");
        assertFalse(owner1.shouldSteal(), "degraded scheduler does not steal");
        dir.getOrCreate(3);
        assertFalse(dir.autonomousSchedulerOf(3).isDegraded(),
                "new region not assigned to degraded scheduler");
        assertEquals(1L, dir.coordinator().getStats()
                .get("scheduler_degraded_transitions"));
    }

    @Test
    void transferAcceptThenReleaseExactlyOnce() {
        RegionDirectory dir = directory(2);
        List<String> order = new ArrayList<>();
        long id = dir.beginTransfer(1, 2, "entity",
                () -> order.add("accept"),
                () -> order.add("release"),
                () -> order.add("abort"));
        assertTrue(id >= 0);
        tick(dir, 2);
        assertEquals(List.of("accept"), order);
        assertEquals(CrossRegionTransfer.State.ACCEPTED,
                dir.transfers().stateOf(id));
        tick(dir, 1);
        assertEquals(List.of("accept", "release"), order);
        assertNull(dir.transfers().stateOf(id), "committed transfer cleaned up");
        assertEquals(1L, dir.transfers().getStats().get("transfer_committed"));
    }

    @Test
    void transferTimeoutAbortsAndLateAcceptSkipped() {
        RegionDirectory dir = directory(2);
        AtomicInteger accepts = new AtomicInteger();
        AtomicInteger aborts = new AtomicInteger();
        long id = dir.beginTransfer(1, 2, "entity",
                accepts::incrementAndGet,
                () -> { },
                aborts::incrementAndGet);
        dir.transfers().sweepTimeouts(1, -1L);
        tick(dir, 1);
        assertEquals(1, aborts.get(), "onAbort runs on source tick");
        tick(dir, 2);
        assertEquals(0, accepts.get(), "late accept skipped, no duplication");
        assertEquals(1L, dir.transfers().getStats()
                .get("transfer_late_accept_skipped"));
        assertNull(dir.transfers().stateOf(id));
    }

    @Test
    void transferAckTimeoutUnknownThenLateAckCommits() {
        RegionDirectory dir = directory(2);
        AtomicInteger releases = new AtomicInteger();
        long id = dir.beginTransfer(1, 2, "entity",
                () -> { }, releases::incrementAndGet, () -> { });
        tick(dir, 2);
        dir.transfers().sweepTimeouts(1, -1L);
        assertEquals(CrossRegionTransfer.State.UNKNOWN,
                dir.transfers().stateOf(id));
        assertEquals(0, releases.get(), "no rollback/release while UNKNOWN");
        tick(dir, 1);
        assertEquals(1, releases.get(), "late ack commits and releases once");
        assertNull(dir.transfers().stateOf(id));
    }
}
