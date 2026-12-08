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

import java.util.concurrent.TimeUnit;

/**
 * Platform-agnostic scheduling abstraction used by spark-common.
 *
 * <p>All recurring work, delayed work and one-off background work in spark-common is
 * routed through this interface instead of the platform creating its own threads.
 * On LMili the implementation delegates to {@code Mili.scheduler()}, so no plugin
 * owned threads are ever created and periodic tasks use the self-rescheduling chain
 * pattern required by the LMILI_REQUIRED delegation.</p>
 *
 * <p>The default {@link ThreadSparkTaskScheduler} exists only for environments without
 * a managed scheduler (unit tests, standalone tooling). Platforms targeting LMili must
 * supply an LMili backed implementation.</p>
 */
public interface SparkTaskScheduler {

    /**
     * Executes the task once, asynchronously.
     *
     * @param task the task
     */
    void execute(Runnable task);

    /**
     * Executes the task once after the given delay.
     *
     * @param delay the delay
     * @param unit the delay unit
     * @param task the task
     */
    void delayed(long delay, TimeUnit unit, Runnable task);

    /**
     * Executes the task repeatedly until cancelled.
     *
     * <p>Implementations must guarantee that a new round is only scheduled after the
     * previous round has finished, so a slow round can never cause overlapping runs.</p>
     *
     * @param initialDelay the delay before the first run
     * @param period the delay between runs
     * @param unit the time unit
     * @param task the task
     * @return a handle used to cancel the recurring task
     */
    Handle atFixedRate(long initialDelay, long period, TimeUnit unit, Runnable task);

    /**
     * Executes the task on the platform's primary/global tick thread if there is one.
     *
     * <p>Implementations without such a thread may simply run the task inline.</p>
     *
     * @param task the task
     */
    void sync(Runnable task);

    /**
     * Releases any resources held by this scheduler.
     *
     * <p>LMili backed implementations are managed by the server and do nothing here.</p>
     */
    default void close() {
        // no-op by default
    }

    /**
     * Handle for a cancellable scheduled task.
     */
    interface Handle {
        /** A handle that does nothing. */
        Handle NONE = () -> {
        };

        /**
         * Cancels the task if it has not started yet.
         */
        void cancel();
    }
}
