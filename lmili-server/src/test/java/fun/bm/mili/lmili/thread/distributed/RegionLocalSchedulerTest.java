package fun.bm.mili.lmili.thread.distributed;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分布式协调调度核心契约测试（纯逻辑，无 Minecraft 依赖）：
 * phase 本地顺序、邮箱两阶段 commit 时机、去重、背压重试、
 * 超龄 abort、租约冲突 fail-safe、关闭结清。
 */
class RegionLocalSchedulerTest {

    private static RegionLocalScheduler scheduler(long regionId) {
        return new RegionLocalScheduler(regionId, 4, 4, 16, 200, 200);
    }

    private static void tick(RegionLocalScheduler s, RegionDirectory dir, List<String> log) {
        s.executeTickPhases(
                () -> log.add("chunk"),
                () -> log.add("entity"),
                () -> log.add("blockEntity"),
                dir);
    }

    @Test
    void phasesRunInLocalOrderAndEpochAdvances() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = scheduler(1);
        List<String> log = new ArrayList<>();
        tick(a, dir, log);
        tick(a, dir, log);
        assertEquals(List.of("chunk", "entity", "blockEntity",
                "chunk", "entity", "blockEntity"), log);
        assertEquals(2, a.epoch());
    }

    @Test
    void crossRegionMessageCommitsAtTargetTickBoundaryBeforePhases() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = dir.getOrCreate(1);
        RegionLocalScheduler b = dir.getOrCreate(2);
        List<String> log = new ArrayList<>();
        RegionMessage msg = a.newMessage(2, RegionMessage.Kind.DEFERRED_CHUNK_OP,
                "test", () -> log.add("commit"));
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, dir.routePrepare(msg));
        // prepare 不执行 payload
        assertTrue(log.isEmpty());
        tick(b, dir, log);
        assertEquals(List.of("commit", "chunk", "entity", "blockEntity"), log);
        assertEquals(RegionMessage.State.COMMITTED, msg.state());
    }

    @Test
    void duplicatePrepareDoesNotExecuteTwice() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = dir.getOrCreate(1);
        RegionLocalScheduler b = dir.getOrCreate(2);
        AtomicInteger runs = new AtomicInteger();
        RegionMessage msg = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, dir.routePrepare(msg));
        // 同一信封重复 prepare（重试竞态）：去重命中
        assertEquals(RegionMessage.PrepareResult.DUPLICATE, b.offerPrepare(msg));
        tick(b, dir, new ArrayList<>());
        assertEquals(1, runs.get());
    }

    @Test
    void backpressureRetainsAndRetriesNextTick() {
        RegionDirectory dir = new RegionDirectory();
        // 目标邮箱容量 1：第一条占满，第二条背压进发送方重试
        RegionLocalScheduler a = new RegionLocalScheduler(1, 4, 4, 16, 200, 200);
        RegionLocalScheduler b = new RegionLocalScheduler(2, 1, 4, 16, 200, 200);
        // 手工目录替换：用反射-free 的方式——直接测 offer/enqueue 语义
        AtomicInteger runs = new AtomicInteger();
        RegionMessage first = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet);
        RegionMessage second = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, b.offerPrepare(first));
        assertEquals(RegionMessage.PrepareResult.BACKPRESSURE, b.offerPrepare(second));
        assertTrue(a.enqueueRetry(second));
        // 目标 tick commit 第一条，腾出邮箱
        tick(b, dir, new ArrayList<>());
        assertEquals(1, runs.get());
        // 发送方 tick 重投第二条（经目录新建的 region2 调度器会
        // 与手工 b 分离，故此处直接验证重试队列保留语义）
        assertEquals(1, a.retrySize());
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, b.offerPrepare(second));
        tick(b, dir, new ArrayList<>());
        assertEquals(2, runs.get());
    }

    @Test
    void staleMessageAbortsWithoutExecuting() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = dir.getOrCreate(1);
        // maxAge=1 epoch：prepare 后目标空转 3 tick 再 drain 预算外…
        // 用 drainBudget=1 + 先塞一条占预算，验证超龄判定路径
        RegionLocalScheduler b = new RegionLocalScheduler(2, 4, 4, 1, 1, 200);
        AtomicInteger runs = new AtomicInteger();
        RegionMessage blocker = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, () -> { });
        RegionMessage stale = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, b.offerPrepare(blocker));
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, b.offerPrepare(stale));
        // tick1: commit blocker（预算 1）；tick2/3: stale 已超龄
        tick(b, dir, new ArrayList<>());
        tick(b, dir, new ArrayList<>());
        tick(b, dir, new ArrayList<>());
        assertEquals(0, runs.get());
        assertEquals(RegionMessage.State.ABORTED, stale.state());
    }

    @Test
    void localPriorityQueueRunsBeforePhasesInPriorityOrder() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = scheduler(1);
        List<String> log = new ArrayList<>();
        assertTrue(a.submitLocal(RegionLocalScheduler.LocalPriority.LOW,
                () -> log.add("low")));
        assertTrue(a.submitLocal(RegionLocalScheduler.LocalPriority.HIGH,
                () -> log.add("high")));
        assertTrue(a.submitLocal(RegionLocalScheduler.LocalPriority.NORMAL,
                () -> log.add("normal")));
        tick(a, dir, log);
        assertEquals(List.of("high", "normal", "low",
                "chunk", "entity", "blockEntity"), log);
    }

    @Test
    void commitFailureAbortsOnlyThatMessage() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = dir.getOrCreate(1);
        RegionLocalScheduler b = dir.getOrCreate(2);
        AtomicInteger runs = new AtomicInteger();
        dir.routePrepare(a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, () -> { throw new IllegalStateException("boom"); }));
        dir.routePrepare(a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet));
        List<String> log = new ArrayList<>();
        tick(b, dir, log);
        assertEquals(1, runs.get());
        assertEquals(List.of("chunk", "entity", "blockEntity"), log);
    }

    @Test
    void closeAbortsPendingAndRejectsNewPrepare() {
        RegionDirectory dir = new RegionDirectory();
        RegionLocalScheduler a = dir.getOrCreate(1);
        RegionLocalScheduler b = dir.getOrCreate(2);
        AtomicInteger runs = new AtomicInteger();
        RegionMessage msg = a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                null, runs::incrementAndGet);
        assertEquals(RegionMessage.PrepareResult.ACCEPTED, dir.routePrepare(msg));
        dir.remove(2);
        assertEquals(RegionMessage.State.ABORTED, msg.state());
        assertEquals(0, runs.get());
        assertTrue(b.isClosed());
        assertEquals(RegionMessage.PrepareResult.REJECTED,
                b.offerPrepare(a.newMessage(2, RegionMessage.Kind.CROSS_REGION_TASK,
                        null, () -> { })));
        assertFalse(b.submitLocal(RegionLocalScheduler.LocalPriority.NORMAL, () -> { }));
    }
}
