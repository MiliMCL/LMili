package fun.bm.mili.lmili.thread.scheduler.execute;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SchedulerLifecycle} 提交闸门回归测试。
 *
 * <p>守护 S-01：非 RUNNING 阶段被拒绝的提交必须归还 submitGate；
 * 否则一次拒绝会永久占住锁，让后续所有提交/关闭路径阻塞。</p>
 */
class SchedulerLifecycleTest {

    /** 在另一线程执行动作并有界等待：锁若泄漏，该线程永远不会完成。 */
    private static boolean runsWithin(final Runnable action, final long millis) throws InterruptedException {
        final AtomicBoolean done = new AtomicBoolean(false);
        final Thread thread = new Thread(() -> {
            action.run();
            done.set(true);
        });
        thread.start();
        thread.join(millis);
        return done.get();
    }

    @Test
    void closedRejectsAcquireAndReleasesGate() throws InterruptedException {
        final SchedulerLifecycle lifecycle = new SchedulerLifecycle();

        assertTrue(lifecycle.acquireSubmitSlot());
        lifecycle.releaseSubmitSlot();

        assertTrue(lifecycle.halt());
        assertFalse(lifecycle.acquireSubmitSlot(), "CLOSED 阶段不得准入");
        assertFalse(lifecycle.acquireSubmitSlot(), "重复拒绝也不得阻塞");

        // 拒绝分支若没归还 gate，这里会在另一线程永久阻塞
        assertTrue(runsWithin(lifecycle::beginShutdown, 2_000),
                "拒绝分支必须已自行释放 submitGate");
    }

    @Test
    void quiescingRejectsAcquireAndReleasesGate() throws InterruptedException {
        final SchedulerLifecycle lifecycle = new SchedulerLifecycle();
        assertTrue(lifecycle.beginShutdown());
        assertFalse(lifecycle.acquireSubmitSlot(), "QUIESCING 阶段不得准入");
        assertTrue(runsWithin(lifecycle::halt, 2_000),
                "QUIESCING 拒绝分支必须已自行释放 submitGate");
    }
}
