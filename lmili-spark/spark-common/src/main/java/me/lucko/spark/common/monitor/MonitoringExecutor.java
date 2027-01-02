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

package me.lucko.spark.common.monitor;

import me.lucko.spark.common.util.SparkTaskScheduler;

import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * Entry point for spark's periodic monitoring work.
 *
 * <p>This used to own a {@code ScheduledExecutorService}. It now forwards to the
 * platform supplied {@link SparkTaskScheduler}, so on LMili no plugin owned threads
 * are created.</p>
 */
public final class MonitoringExecutor {

    private static volatile SparkTaskScheduler scheduler;

    private MonitoringExecutor() {
        throw new UnsupportedOperationException();
    }

    /**
     * Binds the scheduler used by all monitors.
     *
     * @param scheduler the scheduler
     */
    public static void setScheduler(SparkTaskScheduler scheduler) {
        MonitoringExecutor.scheduler = scheduler;
    }

    /**
     * Executes a task once, asynchronously.
     *
     * @param command the task
     */
    public static void execute(Runnable command) {
        current().execute(command);
    }

    /**
     * Schedules a task to run repeatedly, with a random initial delay so the various
     * monitors do not all poll at the same instant.
     *
     * @param command the task
     * @param periodMillis the period in milliseconds
     * @return a handle used to cancel the task
     */
    public static SparkTaskScheduler.Handle atFixedRateMillis(Runnable command, long periodMillis) {
        // schedule the task with a random initial delay to avoid all fixed rate tasks running at the same time
        long delay = ThreadLocalRandom.current().nextLong(Math.min(periodMillis, 10_000L));
        return current().atFixedRate(delay, periodMillis, MILLISECONDS, command);
    }

    private static SparkTaskScheduler current() {
        SparkTaskScheduler scheduler = MonitoringExecutor.scheduler;
        if (scheduler == null) {
            throw new IllegalStateException("MonitoringExecutor has not been bound to a SparkTaskScheduler yet");
        }
        return scheduler;
    }
}
