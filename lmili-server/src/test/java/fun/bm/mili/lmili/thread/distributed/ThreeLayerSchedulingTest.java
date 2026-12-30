package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 三层分布式协调调度契约（纯逻辑，无 Minecraft 依赖）：
 * C 全局负载协调（分配/负载交换/再平衡/迁移不丢消息）、
 * A 多自治调度器（各管一部分 region、负载交换、窃取决策）、
 * B 分布式任务队列接入（本地任务经共享池领取、epoch 校验）。
 */
class ThreeLayerSchedulingTest {

    private static GlobalLoadCoordinator.Params params() {
        return new GlobalLoadCoordinator.Params(
                1_000_000L, 0.25, 4, 0L, 60_000_000_000L);
    }

    private static RegionDirectory directory(int schedulers) {
        return new RegionDirectory(schedulers, 4096, 2, params());
    }

    private static void tick(RegionDirectory dir, long regionId, List<String> log) {
        dir.getOrCreate(regionId).executeTickPhases(
                () -> log.add("chunk" + regionId),
                () -> log.add("entity" + regionId),
                () -> log.add("be" + regionId),
                dir);
        dir.afterRegionTick(regionId);
    }

    @Test
    void regionsDistributedAcrossAutonomousSchedulers() {
        RegionDirectory dir = directory(3);
        for (long regionId = 1; regionId <= 9; regionId++) {
            dir.getOrCreate(regionId);
        }
        // C 层分配：9 个 region 分散到 3 个自治调度器
        int total = 0;
        for (AutonomousScheduler scheduler : dir.autonomousSchedulers()) {
            assertTrue(scheduler.regionCount() >= 1,
                    "scheduler " + scheduler.schedulerId + " should own regions");
            total += scheduler.regionCount();
        }
        assertEquals(9, total);
        assertEquals(9, dir.coordinator().getStats().get("assigned_regions"));
        // 每 region 归属唯一且可查
        for (long regionId = 1; regionId <= 9; regionId++) {
            assertNotNull(dir.autonomousSchedulerOf(regionId));
            assertEquals(1L, dir.coordinator().assignmentOf(regionId).epoch());
        }
    }

    @Test
    void loadExchangePublishesAndBroadcastsPeerView() {
        RegionDirectory dir = directory(2);
        dir.getOrCreate(1);
        dir.getOrCreate(2);
        tick(dir, 1, new ArrayList<>());
        Map<Integer, LoadSnapshot.SchedulerLoad> loads =
                dir.coordinator().exchangeLoads();
        assertEquals(2, loads.size());
        for (AutonomousScheduler scheduler : dir.autonomousSchedulers()) {
            // peer view 已广播到每个自治调度器
            assertEquals(2, scheduler.peerLoads().size());
            LoadSnapshot.SchedulerLoad load = loads.get(scheduler.schedulerId);
            assertEquals(scheduler.regionCount(), load.regionCount());
            assertEquals(load.regions().size(), load.regionCount());
        }
    }

    @Test
    void localTaskRunsThroughDistributedQueueAtTickBoundary() {
        RegionDirectory dir = directory(2);
        RegionLocalScheduler region = dir.getOrCreate(1);
        List<String> log = new ArrayList<>();
        assertTrue(region.submitLocal(RegionLocalScheduler.LocalPriority.LOW,
                () -> log.add("low")));
        assertTrue(region.submitLocal(RegionLocalScheduler.LocalPriority.HIGH,
                () -> log.add("high")));
        // 任务在 B 层共享池中，绑定 region 1
        assertEquals(2, dir.taskQueue().depthForRegion(1));
        tick(dir, 1, log);
        assertEquals(List.of("high", "low", "chunk1", "entity1", "be1"), log);
        assertEquals(0, dir.taskQueue().depth());
    }

    @Test
    void unboundTaskClaimedByWorkerWithStealDecision() {
        RegionDirectory dir = directory(2);
        dir.getOrCreate(1);
        dir.getOrCreate(2);
        AutonomousScheduler home = dir.autonomousSchedulerOf(1);
        AutonomousScheduler other = dir.autonomousSchedulers().stream()
                .filter(s -> s != home).findFirst().orElseThrow();
        AtomicInteger runs = new AtomicInteger();
        // home 积压无绑定任务达到窃取阈值（2）
        assertTrue(home.submitUnboundTask(DistributedTaskQueue.Priority.NORMAL,
                runs::incrementAndGet));
        assertTrue(home.submitUnboundTask(DistributedTaskQueue.Priority.NORMAL,
                runs::incrementAndGet));
        dir.coordinator().exchangeLoads();
        // 对端自己无积压 + peer 积压达阈值 → 窃取决策开启
        assertTrue(other.shouldSteal());
        assertEquals(2, other.claimAndRunUnbound("worker", 4));
        assertEquals(2, runs.get());
        assertEquals(2L, dir.taskQueue().getStats().get("task_stolen"));
    }

    @Test
    void migrationPreservesMailboxAndQueuedTasks() {
        RegionDirectory dir = directory(2);
        RegionLocalScheduler source = dir.getOrCreate(1);
        RegionLocalScheduler target = dir.getOrCreate(2);
        AutonomousScheduler from = dir.autonomousSchedulerOf(2);
        AutonomousScheduler to = dir.autonomousSchedulers().stream()
                .filter(s -> s != from).findFirst().orElseThrow();
        // 迁移前：邮箱里一条跨 region 消息 + B 层一条本地任务
        AtomicInteger mailboxRuns = new AtomicInteger();
        AtomicInteger taskRuns = new AtomicInteger();
        assertEquals(RegionMessage.PrepareResult.ACCEPTED,
                dir.routePrepare(source.newMessage(2,
                        RegionMessage.Kind.CROSS_REGION_TASK, null,
                        mailboxRuns::incrementAndGet)));
        assertTrue(target.submitLocal(RegionLocalScheduler.LocalPriority.NORMAL,
                taskRuns::incrementAndGet));
        long epochBefore = dir.coordinator().assignmentOf(2).epoch();

        assertTrue(dir.coordinator().migrate(2, to.schedulerId, System.nanoTime()));
        // epoch 递增、归属切换、region 单元对象不变（消息不丢）
        assertEquals(epochBefore + 1, dir.coordinator().assignmentOf(2).epoch());
        assertSame(to, dir.autonomousSchedulerOf(2));
        assertSame(target, dir.get(2));
        assertFalse(from.ownsRegion(2));
        assertTrue(to.ownsRegion(2));

        // tick 后邮箱消息与旧 epoch 本地任务都恰好执行一次
        // （旧 epoch 任务领取时校验失败重入队，随后以新 epoch 执行）
        tick(dir, 2, new ArrayList<>());
        tick(dir, 2, new ArrayList<>());
        assertEquals(1, mailboxRuns.get());
        assertEquals(1, taskRuns.get());
    }

    @Test
    void rebalanceMovesRegionFromBusiestToIdlest() {
        RegionDirectory dir = directory(2);
        // 手工制造不均：把 4 个 region 全迁到调度器 0，
        // 并给其中 region 塞邮箱积压抬高负载分
        for (long regionId = 1; regionId <= 4; regionId++) {
            dir.getOrCreate(regionId);
        }
        for (long regionId = 1; regionId <= 4; regionId++) {
            if (dir.autonomousSchedulerOf(regionId).schedulerId != 0) {
                dir.coordinator().migrate(regionId, 0, System.nanoTime());
            }
            dir.coordinator().renewLease(regionId);
        }
        assertEquals(4, dir.autonomousSchedulers().get(0).regionCount());
        assertEquals(0, dir.autonomousSchedulers().get(1).regionCount());
        // 邮箱积压使负载分显著不均
        RegionLocalScheduler sender = dir.getOrCreate(99);
        for (long regionId = 1; regionId <= 4; regionId++) {
            for (int i = 0; i < 200; i++) {
                dir.routePrepare(sender.newMessage(regionId,
                        RegionMessage.Kind.CROSS_REGION_TASK, null, () -> { }));
            }
            dir.coordinator().renewLease(regionId);
        }
        int moved = dir.rebalanceNow();
        assertTrue(moved >= 1, "rebalance should migrate at least one region");
        assertTrue(dir.autonomousSchedulers().get(1).regionCount() >= 1);
        // 迁移后消息仍在各 region 邮箱，未丢失
        int mailbox = 0;
        for (long regionId = 1; regionId <= 4; regionId++) {
            mailbox += dir.get(regionId).mailboxSize();
        }
        assertEquals(800, mailbox);
    }

    @Test
    void removeRegionUnassignsAndCloses() {
        RegionDirectory dir = directory(2);
        RegionLocalScheduler region = dir.getOrCreate(1);
        assertNotNull(dir.autonomousSchedulerOf(1));
        dir.remove(1);
        assertNull(dir.get(1));
        assertNull(dir.autonomousSchedulerOf(1));
        assertTrue(region.isClosed());
        // 同 id 重建是全新单元并重新分配
        RegionLocalScheduler rebuilt = dir.getOrCreate(1);
        assertFalse(rebuilt.isClosed());
        assertNotNull(dir.autonomousSchedulerOf(1));
    }

    @Test
    void unifiedModeStillSelectableViaConfigParse() {
        // 旧 unified 模式仍可切换（模式解析契约不变）
        assertEquals(fun.bm.mili.config.modules.experiment
                        .DistributedSchedulingConfig.Mode.UNIFIED,
                fun.bm.mili.config.modules.experiment
                        .DistributedSchedulingConfig.parseMode("unified"));
    }
}
