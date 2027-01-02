package fun.bm.mili.lmili.runtime.exec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ManagedExecutors} 生命周期回归测试。
 *
 * <p>守护的不变量：受管执行器统一命名、统一注册、可被统一收尾，且收尾幂等。</p>
 */
class ManagedExecutorsTest {

    @AfterEach
    void tearDown() {
        ManagedExecutors.resetForTests();
    }

    @Test
    void scheduledExecutorIsRegisteredAndNamed() throws Exception {
        final ScheduledExecutorService exec =
                ManagedExecutors.schedule("test-scheduled-a", 1);
        assertTrue(ManagedExecutors.snapshot().containsKey("test-scheduled-a"));
        assertFalse(exec.isShutdown());

        // 线程名走统一前缀，便于框架线程白名单识别
        final AtomicBoolean ran = new AtomicBoolean(false);
        exec.submit(() -> ran.set(
                Thread.currentThread().getName().startsWith("LMili-Managed-"))).get(2, TimeUnit.SECONDS);
        assertTrue(ran.get(), "受管线程应使用统一命名");
    }

    @Test
    void duplicateRegistrationIsRejected() {
        ManagedExecutors.single("test-dup");
        assertThrows(IllegalStateException.class,
                () -> ManagedExecutors.single("test-dup"),
                "同名重复注册必须被拒绝，避免静默替换导致关闭遗漏");
    }

    @Test
    void shutdownAllClosesEveryRegisteredExecutorAndIsIdempotent() {
        final ExecutorService a = ManagedExecutors.single("test-all-a");
        final ScheduledExecutorService b = ManagedExecutors.schedule("test-all-b", 1);
        ManagedExecutors.shutdownAll();

        assertTrue(a.isShutdown());
        assertTrue(b.isShutdown());
        assertEquals(0, ManagedExecutors.size());

        // 幂等：再次收尾不得抛异常
        ManagedExecutors.shutdownAll();
        assertEquals(0, ManagedExecutors.size());
    }

    @Test
    void plainSingleExecutorWorks() throws Exception {
        final ExecutorService exec = ManagedExecutors.single("test-plain");
        final AtomicBoolean ran = new AtomicBoolean(false);
        exec.submit(() -> ran.set(true)).get(2, TimeUnit.SECONDS);
        assertTrue(ran.get());
    }

    @Test
    void daemonThreadIsNamedAndInterruptedByShutdownAll() throws Exception {
        final CountDownLatch stopped = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean(false);
        final Thread thread = ManagedExecutors.daemonThread("test-thread", () -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    Thread.sleep(20L);
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                interrupted.set(true);
                stopped.countDown();
            }
        });
        assertTrue(thread.getName().startsWith("LMili-Managed-"), "受管线程应使用统一命名");
        thread.start();

        ManagedExecutors.shutdownAll();
        assertTrue(stopped.await(2, TimeUnit.SECONDS), "shutdownAll 应中断并等到裸线程退出");
        assertTrue(interrupted.get());
    }
}
