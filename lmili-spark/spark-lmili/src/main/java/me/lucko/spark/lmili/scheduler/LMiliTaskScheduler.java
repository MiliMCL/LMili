/*
 * This file is part of spark.
 *
 *  Copyright (c) lucko (Luck) <luck@lucko.me>
 *  Copyright (c) contributors
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package me.lucko.spark.lmili.scheduler;

import fun.bm.mili.api.CancellableTask;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.Scheduler;
import me.lucko.spark.common.util.SparkTaskScheduler;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link SparkTaskScheduler} backed by the LMili unified scheduling API.
 *
 * <p>No plugin owned threads are created anywhere in this class. One-off and delayed
 * work is handed to {@code Mili.scheduler()}, while recurring work is implemented as a
 * self-rescheduling chain: each round schedules the next one only after it finishes, so a
 * slow round can never cause overlapping runs (LMili has no fixed-rate primitive).</p>
 *
 * <p>During the short window before {@code RegionTickPool} finishes initialising,
 * {@link Mili#isSupported()} is false and {@code Mili.scheduler()} would be a no-op. In
 * that window tasks fall back to the legacy {@code Bukkit} scheduler, which LMili bridges
 * onto its own facilities, so nothing is silently dropped.</p>
 */
public final class LMiliTaskScheduler implements SparkTaskScheduler {

    /** Approximate number of milliseconds per Minecraft tick, used for the legacy fallback. */
    private static final long MILLIS_PER_TICK = 50L;

    private final JavaPlugin plugin;
    private final AtomicBoolean degradedWarned = new AtomicBoolean(false);
    private final Set<CancellableTask> tracked = new CopyOnWriteArraySet<>();

    public LMiliTaskScheduler(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(Runnable task) {
        Scheduler scheduler = mili();
        if (scheduler != null) {
            track(scheduler.runAsyncCancellable(task));
            return;
        }
        fallbackAsync(task);
    }

    @Override
    public void delayed(long delay, TimeUnit unit, Runnable task) {
        submitDelayed(delay, unit, task);
    }

    /**
     * Submits a delayed task, returning its handle (or {@link CancellableTask#NONE}).
     */
    private CancellableTask submitDelayed(long delay, TimeUnit unit, Runnable task) {
        long millis = Math.max(0L, unit.toMillis(delay));

        Scheduler scheduler = mili();
        if (scheduler != null) {
            CancellableTask handle = scheduler.runDelayedCancellable(task, millis, TimeUnit.MILLISECONDS);
            track(handle);
            return handle;
        }

        fallbackDelayed(millis, task);
        return CancellableTask.NONE;
    }

    @Override
    public Handle atFixedRate(long initialDelay, long period, TimeUnit unit, Runnable task) {
        long firstDelayMillis = Math.max(0L, unit.toMillis(initialDelay));
        long periodMillis = Math.max(1L, unit.toMillis(period));

        AtomicBoolean stopped = new AtomicBoolean(false);
        AtomicReference<CancellableTask> current = new AtomicReference<>();

        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (stopped.get() || !this.plugin.isEnabled()) {
                return;
            }
            try {
                task.run();
            } catch (Throwable t) {
                logWarning("periodic task failed: " + t);
            }
            if (stopped.get() || !this.plugin.isEnabled()) {
                return;
            }
            // schedule the next round only after this one completed
            current.set(submitDelayed(periodMillis, TimeUnit.MILLISECONDS, step[0]));
        };
        current.set(submitDelayed(firstDelayMillis, TimeUnit.MILLISECONDS, step[0]));

        return new Handle() {
            @Override
            public void cancel() {
                stopped.set(true);
                CancellableTask handle = current.get();
                if (handle != null && handle != CancellableTask.NONE) {
                    try {
                        handle.cancel();
                    } catch (RuntimeException ignored) {
                        // already finished or the server is shutting down
                    }
                }
            }
        };
    }

    @Override
    public void sync(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        // legacy bridge: LMili routes this onto the global tick thread
        Bukkit.getScheduler().runTask(this.plugin, task);
    }

    @Override
    public void close() {
        for (CancellableTask handle : this.tracked) {
            try {
                handle.cancel();
            } catch (RuntimeException ignored) {
                // already finished or the server is shutting down
            }
        }
        this.tracked.clear();
    }

    private Scheduler mili() {
        try {
            return Mili.isSupported() ? Mili.scheduler() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void fallbackAsync(Runnable task) {
        warnDegraded("async");
        Bukkit.getScheduler().runTaskAsynchronously(this.plugin, task);
    }

    private void fallbackDelayed(long millis, Runnable task) {
        warnDegraded("delayed");
        long delayTicks = Math.max(1L, (millis + MILLIS_PER_TICK - 1) / MILLIS_PER_TICK);
        Bukkit.getScheduler().runTaskLater(this.plugin, task, delayTicks);
    }

    private void warnDegraded(String kind) {
        if (this.degradedWarned.compareAndSet(false, true)) {
            this.plugin.getLogger().warning("spark: LMili scheduler not ready, " + kind +
                    " task temporarily routed through the legacy scheduler bridge.");
        }
    }

    private void logWarning(String message) {
        this.plugin.getLogger().warning("spark: " + message);
    }

    void track(CancellableTask handle) {
        if (handle == null || handle == CancellableTask.NONE) {
            return;
        }
        this.tracked.add(handle);
        // Mili start - fix(perf): 原实现用 isCancelled 过滤，但正常完成的句柄 state=COMPLETED，
        // isCancelled() 恒为 false —— 集合只增不减。>=64 之后每次 add 都会触发一次
        // CopyOnWriteArraySet.removeIf 的全量数组复制，高频提交场景（如本调度器驱动的
        // spark 采样链，默认每 10ms 一轮）下开销随存活时间线性累积，表现为持续的
        // CPU 抬升与偶发 tick 抖动。改用 isDone（含 COMPLETED/FAILED/CANCELLED），
        // 完成即被清理，集合规模稳定在“在途任务数”。
        if (this.tracked.size() >= 64) {
            this.tracked.removeIf(CancellableTask::isDone);
        }
        // Mili end
    }

    /** 当前被跟踪的在途任务句柄数（包级可见，供单测守护上面这个清理逻辑）。 */
    int trackedCount() {
        return this.tracked.size();
    }
}
