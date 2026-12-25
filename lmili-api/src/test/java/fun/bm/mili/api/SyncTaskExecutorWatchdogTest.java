package fun.bm.mili.api;

import fun.bm.mili.lmili.api.identity.PluginId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 验证 {@link SyncTaskExecutor} 的共享 watchdog 行为。
 *
 * <p>改造前：每个 interruptSensitive 任务都会 {@code new Thread(...)} 并做
 * {@code Thread.getAllStackTraces()} 全 JVM 快照；改造后由单条 daemon 调度线程
 * 轮询活动任务表。本测试锁定「超时仍会被中断」这一原有语义，防止优化把防护改没。</p>
 */
class SyncTaskExecutorWatchdogTest {

    private static final PluginId OWNER = PluginId.parse("xucy.mili.test");

    /** 统计指定前缀的存活线程名。 */
    private static List<String> threadNamesStartingWith(final String prefix) {
        final List<String> names = new ArrayList<>();
        for (final Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith(prefix)) {
                names.add(thread.getName());
            }
        }
        return names;
    }

    @Test
    void interruptSensitiveTaskTimesOutAndGetsInterrupted() {
        final SyncTaskConstraints constraints = SyncTaskConstraints.builder()
                .timeout(50, TimeUnit.MILLISECONDS)
                .interruptSensitive(true)
                .description("test-interrupt")
                .build();

        final long startNanos = System.nanoTime();
        final SyncTaskResult<String> result = SyncTaskExecutor.getInstance().execute(
                OWNER,
                () -> {
                    try {
                        Thread.sleep(5_000L);
                    } catch (final InterruptedException interrupted) {
                        return "interrupted";
                    }
                    return "completed";
                },
                constraints
        );
        final long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        assertTrue(result.isTimeout(), "超时未生效：failureReason=" + safeReason(result));
        // 50ms 阈值 + 100ms 轮询周期，正常应在数百毫秒内返回；远小于任务的 5s 睡眠
        assertTrue(elapsedMillis < 2_000L,
                "watchdog 未及时中断任务，实际耗时 " + elapsedMillis + "ms");
        assertFalse(Thread.currentThread().isInterrupted(), "中断标志应已被 sleep 清除");
    }

    @Test
    void nonInterruptSensitiveTaskIsNotInterrupted() {
        // 与 chunk tick 相同的约束形态：只测量、不中断。
        final SyncTaskConstraints constraints = SyncTaskConstraints.builder()
                .timeout(20, TimeUnit.MILLISECONDS)
                .allowNestedSync(false)
                .interruptSensitive(false)
                .description("chunk-tick-like")
                .build();

        final java.util.concurrent.atomic.AtomicBoolean interrupted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final long startNanos = System.nanoTime();
        SyncTaskExecutor.getInstance().execute(
                OWNER,
                () -> {
                    try {
                        Thread.sleep(200L);
                    } catch (final InterruptedException e) {
                        interrupted.set(true);
                    }
                    return "completed";
                },
                constraints
        );
        final long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;

        assertFalse(interrupted.get(), "不可中断约束不得 interrupt 任务线程");
        assertTrue(elapsedMillis >= 150L,
                "任务被提前中断，实际耗时 " + elapsedMillis + "ms（应完整跑完 200ms）");
    }

    @Test
    void noPerTaskWatchdogThreadsAreCreated() {
        // 旧实现的线程名格式为 "SyncTask-Watchdog-<threadId>"，新实现仅有一条共享
        // "Mili-SyncTask-Watchdog"。执行一次 interruptSensitive 快任务后确认无遗留。
        final int before = threadNamesStartingWith("SyncTask-Watchdog-").size();

        final SyncTaskConstraints constraints = SyncTaskConstraints.builder()
                .timeout(1, TimeUnit.SECONDS)
                .interruptSensitive(true)
                .description("test-no-per-task-thread")
                .build();
        final SyncTaskResult<String> result =
                SyncTaskExecutor.getInstance().execute(OWNER, () -> "ok", constraints);
        assertTrue(result.isSuccess(), safeReason(result));

        // 给共享 watchdog 一个轮询周期的时间再统计
        try {
            Thread.sleep(150L);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        assertEquals(before, threadNamesStartingWith("SyncTask-Watchdog-").size(),
                "不应为单个任务创建平台 watchdog 线程");
        assertFalse(threadNamesStartingWith("Mili-SyncTask-Watchdog").isEmpty(),
                "共享 watchdog 线程应存在且为常驻 daemon");
    }

    private static String safeReason(final SyncTaskResult<String> result) {
        try {
            return result.failureReason();
        } catch (final RuntimeException ignored) {
            return "<success>";
        }
    }
}
