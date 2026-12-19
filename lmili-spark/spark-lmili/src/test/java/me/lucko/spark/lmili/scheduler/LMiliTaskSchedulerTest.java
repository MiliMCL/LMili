package me.lucko.spark.lmili.scheduler;

import fun.bm.mili.api.CancellableTask;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LMiliTaskScheduler} 任务跟踪集合的回归测试。
 *
 * <p>守护一个真实存在的性能缺陷：{@code track()} 原本用 {@code isCancelled} 清理，
 * 而正常完成的句柄不会进入 CANCELLED 状态，导致 {@code tracked} 只增不减；
 * 集合超过 64 后每次 add 都触发一次全量 {@code removeIf} 数组复制。</p>
 */
class LMiliTaskSchedulerTest {

    private static CancellableTask handle(final boolean done, final boolean cancelled) {
        return new CancellableTask() {
            @Override
            public boolean cancel() {
                return false;
            }

            @Override
            public boolean isCancelled() {
                return cancelled;
            }

            @Override
            public boolean isDone() {
                return done;
            }
        };
    }

    private static LMiliTaskScheduler newScheduler() {
        // track()/trackedCount() 不触碰 plugin 字段，传 null 即可
        return new LMiliTaskScheduler(null);
    }

    @Test
    void completedHandlesArePrunedInsteadOfAccumulating() {
        final LMiliTaskScheduler scheduler = newScheduler();
        for (int i = 0; i < 500; i++) {
            // 正常完成：isDone=true、isCancelled=false —— 旧实现不会清理这类句柄
            scheduler.track(handle(true, false));
        }
        assertTrue(scheduler.trackedCount() < 64,
                "completed handles must be pruned, but tracked=" + scheduler.trackedCount());
    }

    @Test
    void inFlightHandlesAreRetained() {
        final LMiliTaskScheduler scheduler = newScheduler();
        for (int i = 0; i < 100; i++) {
            scheduler.track(handle(false, false));
        }
        assertEquals(100, scheduler.trackedCount(), "in-flight handles must stay tracked");
    }

    @Test
    void cancelledHandlesArePruned() {
        final LMiliTaskScheduler scheduler = newScheduler();
        for (int i = 0; i < 200; i++) {
            scheduler.track(handle(true, true));
        }
        // 清理按批触发（每满 64 个触发一次），因此稳态计数有界即可 —— 关键是不再随时间无界增长
        assertTrue(scheduler.trackedCount() < 64,
                "cancelled handles must be pruned, but tracked=" + scheduler.trackedCount());
    }

    @Test
    void nullAndNoneAreIgnored() {
        final LMiliTaskScheduler scheduler = newScheduler();
        scheduler.track(null);
        scheduler.track(CancellableTask.NONE);
        assertEquals(0, scheduler.trackedCount());
    }
}
