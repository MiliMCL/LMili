package io.papermc.paper.threadedregions.scheduler;

import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import fun.bm.mili.lmili.thread.scheduler.api.TaskHandle;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 周期任务支持（Bukkit Folia {@code runAtFixedRate} 的真实实现）。
 *
 * <p><strong>背景</strong>：{@link LMiliRegionScheduler} / {@link LMiliGlobalRegionScheduler} /
 * {@link LMiliAsyncScheduler} 原先的 {@code runAtFixedRate} 是"仅执行一次"的退化实现
 * （源码注释自认）。CraftEngine 这类插件把 {@code runRepeating} 当作核心定时手段
 * （资源包生成、状态同步、区块数据刷新等），退化会让全部定时逻辑静默失效。
 *
 * <p><strong>实现方式</strong>：自重排。首轮按 initialDelay 经
 * {@link PluginSchedulerBridge#submitDelayed} 入队；每轮执行完毕后再排下一轮。
 * 由于下一轮的排期发生在本轮执行之后，即使单轮耗时超过周期也不会叠加并发执行
 * （自然串行化，符合 Folia {@code runAtFixedRate} 的语义预期）。
 *
 * <p><strong>取消语义</strong>：句柄持有"下一次"的 {@link TaskHandle}；cancel 时置位
 * 并取消待触发项，已执行的当前轮跑完后不再续排。插件卸载时
 * {@link PluginSchedulerBridge#unloadPlugin} 会取消全部被追踪 handle，周期链自动终止。
 *
 * <p>所有异常均被捕获并记录——周期任务的调度失败不能沿调用栈反向影响调用线程。
 */
final class LMiliRepeatingSchedule {

    private static final Logger LOGGER = LogUtils.getLogger();

    private LMiliRepeatingSchedule() {
    }

    /**
     * 建立周期调度并返回可取消句柄。
     *
     * @param plugin         归属插件
     * @param owner          插件身份（{@code SYSTEM_OWNER_ID} 时跳过准入与配额）
     * @param initialDelayMs 首次延迟（毫秒，&gt;=0）
     * @param periodMs       周期间隔（毫秒，&gt;=1）
     * @param task           每轮执行体；参数为该周期任务的句柄
     * @param onSuccess      每轮成功后的计数回调（可为 null）
     * @param onFailure      每轮失败后的计数回调（可为 null）
     * @param onCancel       被取消时的计数回调（可为 null）
     * @return 周期任务句柄（{@code isRepeatingTask() == true}）
     */
    static @NotNull ScheduledTask repeating(@NotNull final Plugin plugin,
                                            @NotNull final PluginId owner,
                                            final long initialDelayMs,
                                            final long periodMs,
                                            @NotNull final Consumer<ScheduledTask> task,
                                            final @Nullable Runnable onSuccess,
                                            final @Nullable Runnable onFailure,
                                            final @Nullable Runnable onCancel) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean executing = new AtomicBoolean(false);
        final AtomicReference<TaskHandle> next = new AtomicReference<>();
        final AtomicReference<RepeatingTask> self = new AtomicReference<>();

        final Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (cancelled.get()) {
                return;
            }
            executing.set(true);
            try {
                task.accept(self.get());
                if (onSuccess != null) {
                    onSuccess.run();
                }
            } catch (final Throwable t) {
                if (onFailure != null) {
                    onFailure.run();
                }
                // 单轮失败不终止整个周期链（Folia 语义：周期任务异常由插件自行处理）
                LOGGER.error("[LMiliRepeating] repeating task execution failed for plugin {}",
                        plugin.getName(), t);
            } finally {
                executing.set(false);
            }
            if (cancelled.get()) {
                return;
            }
            scheduleNext(plugin, owner, periodMs, tick[0], next, cancelled);
        };

        self.set(new RepeatingTask(plugin, cancelled, executing, next, onCancel));

        // 首轮排期失败（如 bridge 未初始化 / 身份被拒）：立即置为已取消并留痕，
        // 返回的句柄仍报告 repeating，但其后续触发已被禁止。
        if (!scheduleNext(plugin, owner, Math.max(0L, initialDelayMs), tick[0], next, cancelled)) {
            cancelled.set(true);
        }
        return self.get();
    }

    private static boolean scheduleNext(@NotNull final Plugin plugin,
                                        @NotNull final PluginId owner,
                                        final long delayMs,
                                        @NotNull final Runnable tick,
                                        @NotNull final AtomicReference<TaskHandle> next,
                                        @NotNull final AtomicBoolean cancelled) {
        try {
            final TaskHandle handle = PluginSchedulerBridge.submitDelayed(
                    owner,
                    RegionTask.builder(-1L)
                            .name("lmili-repeating-" + owner.value())
                            .task(tick)
                            .build(),
                    delayMs,
                    TimeUnit.MILLISECONDS);
            next.set(handle);
            return true;
        } catch (final Throwable t) {
            // 入队被拒（生命周期/配额/未初始化）→ 终止周期链并记录，避免无限重试刷屏
            cancelled.set(true);
            LOGGER.warn("[LMiliRepeating] failed to enqueue repeating task for plugin {} (chain stopped)",
                    plugin.getName(), t);
            return false;
        }
    }

    private static final class RepeatingTask implements ScheduledTask {

        private final Plugin plugin;
        private final AtomicBoolean cancelled;
        private final AtomicBoolean executing;
        private final AtomicReference<TaskHandle> next;
        private final @Nullable Runnable onCancel;

        private RepeatingTask(@NotNull final Plugin plugin,
                              @NotNull final AtomicBoolean cancelled,
                              @NotNull final AtomicBoolean executing,
                              @NotNull final AtomicReference<TaskHandle> next,
                              final @Nullable Runnable onCancel) {
            this.plugin = plugin;
            this.cancelled = cancelled;
            this.executing = executing;
            this.next = next;
            this.onCancel = onCancel;
        }

        @Override
        @NotNull
        public Plugin getOwningPlugin() {
            return this.plugin;
        }

        @Override
        public boolean isRepeatingTask() {
            return true;
        }

        @Override
        @NotNull
        public CancelledState cancel() {
            if (!this.cancelled.compareAndSet(false, true)) {
                return CancelledState.CANCELLED_ALREADY;
            }
            final TaskHandle pending = this.next.get();
            if (pending != null) {
                try {
                    pending.cancel();
                } catch (final Throwable t) {
                    LOGGER.warn("[LMiliRepeating] cancelling pending trigger failed", t);
                }
            }
            if (this.onCancel != null) {
                this.onCancel.run();
            }
            return CancelledState.CANCELLED_BY_CALLER;
        }

        @Override
        @NotNull
        public ExecutionState getExecutionState() {
            if (!this.cancelled.get()) {
                return ExecutionState.RUNNING;
            }
            return this.executing.get() ? ExecutionState.CANCELLED_RUNNING : ExecutionState.CANCELLED;
        }
    }
}
