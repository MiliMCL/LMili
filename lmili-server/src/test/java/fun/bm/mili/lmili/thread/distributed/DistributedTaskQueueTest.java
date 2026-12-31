package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B 层分布式任务队列契约：动态领取、region 绑定隔离、
 * 优先级/公平、窃取纪律、背压、epoch 重入队、关闭结清。
 */
class DistributedTaskQueueTest {

    @Test
    void boundTaskOnlyClaimedByItsRegionCarrier() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        AtomicInteger runs = new AtomicInteger();
        assertEquals(DistributedTaskQueue.OfferResult.ACCEPTED,
                queue.offer(0, 7L, 1L, DistributedTaskQueue.Priority.NORMAL,
                        runs::incrementAndGet));
        // 其他 region 的载体领不到
        assertNull(queue.claimNext("w", 0, 8L, true, true, 1));
        DistributedTaskQueue.Claim claim =
                queue.claimNext("w", 0, 7L, false, false, 1);
        assertNotNull(claim);
        assertTrue(claim.execute());
        assertFalse(claim.execute()); // 凭证不可复用
        assertEquals(1, runs.get());
        assertEquals(DistributedTaskQueue.State.DONE, claim.task.state());
    }

    @Test
    void priorityThenFifoWithinHome() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        List<String> log = new ArrayList<>();
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.LOW, () -> log.add("low"));
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.HIGH, () -> log.add("high1"));
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.HIGH, () -> log.add("high2"));
        for (int i = 0; i < 3; i++) {
            queue.claimNext("w", 0, DistributedTaskQueue.UNBOUND_REGION,
                    true, false, 1).execute();
        }
        assertEquals(List.of("high1", "high2", "low"), log);
    }

    @Test
    void fairnessRotatesAcrossHomesAtSamePriority() {
        DistributedTaskQueue queue = new DistributedTaskQueue(64);
        List<Integer> homes = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                    DistributedTaskQueue.Priority.NORMAL, () -> homes.add(0));
            queue.offer(1, DistributedTaskQueue.UNBOUND_REGION, 0,
                    DistributedTaskQueue.Priority.NORMAL, () -> homes.add(1));
        }
        for (int i = 0; i < 8; i++) {
            // 领取方开启窃取（自己无积压的模拟：home 2 无任务）
            queue.claimNext("w", 2, DistributedTaskQueue.UNBOUND_REGION,
                    true, true, 1).execute();
        }
        // 公平下限：两个 home 交替服务，不被一方洪泛挤占
        assertEquals(List.of(0, 1, 0, 1, 0, 1, 0, 1), homes);
    }

    @Test
    void stealOnlyWhenIdleOrPeerBackloggedHigh() {
        DistributedTaskQueue queue = new DistributedTaskQueue(64);
        List<String> log = new ArrayList<>();
        // home0 一条 NORMAL，home1 多条 NORMAL
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.NORMAL, () -> log.add("own"));
        for (int i = 0; i < 4; i++) {
            queue.offer(1, DistributedTaskQueue.UNBOUND_REGION, 0,
                    DistributedTaskQueue.Priority.NORMAL, () -> log.add("peer"));
        }
        // 自己有任务 + 对端非 HIGH：先领自己的
        queue.claimNext("w", 0, DistributedTaskQueue.UNBOUND_REGION,
                true, true, 2).execute();
        assertEquals(List.of("own"), log);
        // 自己无任务：窃取对端
        queue.claimNext("w", 0, DistributedTaskQueue.UNBOUND_REGION,
                true, true, 2).execute();
        assertEquals(List.of("own", "peer"), log);
        // 不开窃取：领不到对端
        assertNull(queue.claimNext("w", 0,
                DistributedTaskQueue.UNBOUND_REGION, true, false, 2));
    }

    @Test
    void backpressureAndCloseSettleExplicitly() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        for (int i = 0; i < 16; i++) {
            assertEquals(DistributedTaskQueue.OfferResult.ACCEPTED,
                    queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                            DistributedTaskQueue.Priority.NORMAL, () -> { }));
        }
        assertEquals(DistributedTaskQueue.OfferResult.BACKPRESSURE,
                queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                        DistributedTaskQueue.Priority.NORMAL, () -> { }));
        queue.close();
        assertEquals(0, queue.depth());
        assertEquals(DistributedTaskQueue.OfferResult.REJECTED,
                queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                        DistributedTaskQueue.Priority.NORMAL, () -> { }));
        assertEquals(16L, queue.getStats().get("task_aborted"));
    }

    @Test
    void staleEpochRequeuePreservesTaskExactlyOnce() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        AtomicInteger runs = new AtomicInteger();
        queue.offer(0, 7L, 1L, DistributedTaskQueue.Priority.NORMAL,
                runs::incrementAndGet);
        DistributedTaskQueue.Claim first =
                queue.claimNext("w", 1, 7L, false, false, 1);
        // region 已迁移 epoch 1 -> 2：旧 epoch 重入队不执行
        assertTrue(queue.requeue(first, 2L, 16));
        assertEquals(0, runs.get());
        DistributedTaskQueue.Claim second =
                queue.claimNext("w", 1, 7L, false, false, 1);
        assertEquals(2L, second.task.assignmentEpoch());
        assertTrue(second.execute());
        assertEquals(1, runs.get());
    }

    @Test
    void failedTaskSettlesAndDoesNotBlockQueue() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        AtomicInteger runs = new AtomicInteger();
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.HIGH,
                () -> { throw new IllegalStateException("boom"); });
        queue.offer(0, DistributedTaskQueue.UNBOUND_REGION, 0,
                DistributedTaskQueue.Priority.NORMAL, runs::incrementAndGet);
        DistributedTaskQueue.Claim bad = queue.claimNext("w", 0,
                DistributedTaskQueue.UNBOUND_REGION, true, false, 1);
        try {
            bad.execute();
        } catch (IllegalStateException expected) {
            // 预期：状态结清为 FAILED，异常暴露给领取方
        }
        assertEquals(DistributedTaskQueue.State.FAILED, bad.task.state());
        queue.claimNext("w", 0, DistributedTaskQueue.UNBOUND_REGION,
                true, false, 1).execute();
        assertEquals(1, runs.get());
    }

    @Test
    void ownershipTokenRejectsStaleClaimExactlyOnce() {
        DistributedTaskQueue queue = new DistributedTaskQueue(16);
        AtomicInteger runs = new AtomicInteger();
        queue.offer(0, 7L, 1L, DistributedTaskQueue.Priority.NORMAL,
                runs::incrementAndGet);
        DistributedTaskQueue.Claim first =
                queue.claimNext("w1", 0, 7L, false, false, 1);
        assertNotNull(first);
        // 迁移 epoch 变化：重入队，所有权转移
        assertTrue(queue.requeue(first, 2L, 16));
        DistributedTaskQueue.Claim second =
                queue.claimNext("w2", 1, 7L, false, false, 1);
        assertNotNull(second);
        assertTrue(second.ownerToken != first.ownerToken);
        assertEquals(second.ownerToken, second.task.ownerToken());
        // 旧凭证执行/结清一律拒绝，body 不重复执行
        assertFalse(first.execute());
        assertFalse(first.abort());
        assertEquals(0, runs.get());
        assertTrue(second.execute());
        assertFalse(second.execute());
        assertEquals(1, runs.get());
        assertTrue((Long) queue.getStats()
                .get("task_duplicate_execution_prevented") >= 3L);
    }
}
