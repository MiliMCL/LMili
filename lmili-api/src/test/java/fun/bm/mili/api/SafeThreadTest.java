package fun.bm.mili.api;

import fun.bm.mili.lmili.api.identity.PluginId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SafeThread} 的启动期稳定性回归测试。
 *
 * <p>守护两条不变量：</p>
 * <ul>
 *   <li>识别不到当前插件上下文（onEnable 阶段）时<b>不得</b>抛
 *       {@code NullPointerException: pluginId}，而应回落系统属主；</li>
 *   <li>创建的线程是 daemon、登记进 {@link PluginThreadMonitor}（线程内
 *       {@link SafeThread#isSafeThread()} 为 true）、结束后自动注销。</li>
 * </ul>
 */
class SafeThreadTest {

    private PluginThreadMonitor monitor;

    private void install() {
        final SchedulerSecurityManager security = new SchedulerSecurityManager(true);
        monitor = new PluginThreadMonitor(security);
        UnifiedSchedulerAPI.initialize(security, monitor);
    }

    @AfterEach
    void tearDown() {
        if (monitor != null) {
            monitor.stopMonitoring();
            monitor = null;
        }
    }

    @Test
    void nullOwnerIsAllowedInsteadOfThrowingNpe() {
        // Mili start - fix: 此前 requireNonNull(pluginId) 在启动期直接 NPE
        final SchedulerSecurityManager security = new SchedulerSecurityManager(true);
        assertTrue(security.allowThreadCreation(null, "startup-window"),
                "识别不到属主时必须放行（不得抛 NPE）");
    }

    @Test
    void autoDetectOverloadSurvivesMissingPluginContext() {
        install();
        // 无栈上插件、无 Bukkit：这是 onEnable 阶段的真实形态
        final Thread thread = assertDoesNotThrow(
                () -> SafeThread.create(() -> { }, "auto-detect"));
        assertTrue(thread.isDaemon(), "插件线程必须是 daemon");
    }

    @Test
    void explicitOwnerCreatesRegisteredDaemonThread() throws Exception {
        install();

        final CountDownLatch done = new CountDownLatch(1);
        final AtomicBoolean ran = new AtomicBoolean(false);
        final AtomicBoolean safeInside = new AtomicBoolean(false);

        final Thread thread = SafeThread.create(PluginId.parse("xucy.mili"), () -> {
            ran.set(true);
            safeInside.set(SafeThread.isSafeThread());
            done.countDown();
        }, "unit-test");

        assertTrue(thread.isDaemon(), "插件线程必须是 daemon");
        assertTrue(thread.getName().contains("xucy.mili"), "线程名应携带属主 id");
        assertFalse(SafeThread.isSafeThread(), "创建者（测试）线程不是受控线程");

        thread.start();
        assertTrue(done.await(5, TimeUnit.SECONDS), "SafeThread 未在 5s 内执行完毕");
        assertTrue(ran.get(), "任务体未执行");
        assertTrue(safeInside.get(), "受控线程内部 isSafeThread() 应为 true");
    }

    @Test
    void uncaughtExceptionDoesNotEscape() throws Exception {
        install();

        final CountDownLatch thrown = new CountDownLatch(1);
        final Thread thread = SafeThread.create(PluginId.parse("xucy.mili"), () -> {
            thrown.countDown();
            throw new IllegalStateException("boom");
        }, "failing-task");

        thread.start();
        assertTrue(thrown.await(5, TimeUnit.SECONDS), "任务体未执行到抛异常处");
        thread.join(5000L);
        assertFalse(thread.isAlive(), "抛出未捕获异常的线程应自行终止，不得悬挂");
    }
}
