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

package me.lucko.spark.common.util;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * A {@link SparkTaskScheduler} backed by a {@link ScheduledExecutorService}.
 *
 * <p>This is the fallback implementation used when no platform managed scheduler is
 * available - primarily unit tests and standalone tooling. It must never be used on
 * LMili, where plugins are forbidden from owning threads.</p>
 */
public final class ThreadSparkTaskScheduler implements SparkTaskScheduler {

    private final ScheduledExecutorService executor;
    private final boolean shutdownOnClose;

    public ThreadSparkTaskScheduler(int threads, String namePrefix, boolean daemon) {
        this(new SparkScheduledThreadPoolExecutor(threads, new SparkThreadFactory(namePrefix, daemon)), true);
    }

    public ThreadSparkTaskScheduler(ScheduledExecutorService executor, boolean shutdownOnClose) {
        this.executor = executor;
        this.shutdownOnClose = shutdownOnClose;
    }

    @Override
    public void execute(Runnable task) {
        this.executor.execute(task);
    }

    @Override
    public void delayed(long delay, TimeUnit unit, Runnable task) {
        this.executor.schedule(task, delay, unit);
    }

    @Override
    public Handle atFixedRate(long initialDelay, long period, TimeUnit unit, Runnable task) {
        ScheduledFuture<?> future = this.executor.scheduleAtFixedRate(
                task, Math.max(0, initialDelay), Math.max(1, period), unit
        );
        return () -> future.cancel(false);
    }

    @Override
    public void sync(Runnable task) {
        // no primary thread concept in this fallback - run inline
        task.run();
    }

    @Override
    public void close() {
        if (this.shutdownOnClose) {
            this.executor.shutdown();
        }
    }
}
