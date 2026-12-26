package fun.bm.mili.content;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.CancellableTask;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.Scheduler;
import fun.bm.mili.api.content.ContentOrphanedException;
import fun.bm.mili.api.content.ContentTickContext;
import fun.bm.mili.api.content.ContentTickHandle;
import fun.bm.mili.api.content.ContentTickRegistration;
import fun.bm.mili.api.content.ContentTickRegistry;
import fun.bm.mili.identity.scope.PluginScopeRegistry;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Mili start - fix：内容时间刻引擎（新增内容的专有时间刻）。
 *
 * <p>插件通过 {@code Mili.scheduler().contentTicking()} 注册一个 tick 模板并把具体坐标
 * {@code track} 进去；引擎按周期把所有被追踪的位置经统一调度（{@code forChunk}）投到各自
 * 区块所属区域的 tick 上下文执行。整条链路没有插件侧线程：周期驱动走 LMili 延迟调度，
 * 单条目执行走区域调度，属主归因、守卫准入、配额与禁用联锁全部复用既有体系。</p>
 *
 * <h2>语义</h2>
 * <ul>
 *   <li>模板必须先由 {@link ServerContentRegistry} 登记同名内容 id，否则拒绝注册。</li>
 *   <li>位置随区块卸载 / 世界卸载自动失效（孤儿计数 +1 并 untrack）；处理器抛
 *       {@link ContentOrphanedException} 同样按孤儿处理。</li>
 *   <li>单条目执行超过预算只记账（超预算计数 +1），不中断区域线程；下一轮照常进行。</li>
 *   <li>插件卸载时其模板与全部追踪位置被清理，周期任务取消。</li>
 * </ul>
 */
public final class ContentTickEngine implements ContentTickRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final ContentTickEngine INSTANCE = new ContentTickEngine();

    public static @NotNull ContentTickEngine getInstance() {
        return INSTANCE;
    }

    // Mili start - fix: 周期/排期失败语义常量
    /** tick 周期上限：7 天（以游戏刻计），超出钳制，防 periodTicks*50 溢出。 */
    static final long MAX_PERIOD_TICKS = 20L * 60L * 60L * 24L * 7L;
    /** 连续排期失败达到此次数后停用模板（取消并从索引移除），不再假死。 */
    static final int MAX_CONSECUTIVE_SCHEDULE_FAILURES = 5;
    // Mili end

    /** 已注册的 tick 模板（按内容 id）。 */
    private final ConcurrentHashMap<String, Template> templates = new ConcurrentHashMap<>();

    // Mili start - fix: 已停用模板的累计计数。snapshot 只汇总存活模板的话，
    // 模板因排期失败被停用后其 failureCount 随之消失，诊断上看不到发生过什么。
    private final java.util.concurrent.atomic.AtomicLong retiredOrphans =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong retiredOverBudget =
            new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong retiredFailures =
            new java.util.concurrent.atomic.AtomicLong();
    // Mili end

    private ContentTickEngine() {
    }

    @Override
    public @NotNull ContentTickHandle register(@NotNull final ContentTickRegistration registration) {
        Objects.requireNonNull(registration, "registration");
        final PluginId owner = requireOwner("content tick register");

        // 内容必须已在权威注册表登记，避免出现「有 tick 无定义」的下发缺口
        if (ServerContentRegistry.getInstance().findById(registration.contentId()) == null) {
            throw new IllegalArgumentException("content '" + registration.contentId()
                    + "' is not registered in Mili.contentRegistry(); register it first");
        }
        // Mili start - fix: 属主校验。改造前任何插件都能为他人登记的内容注册
        // tick 模板并覆盖/取消对方模板（接管）。内容登记属主与模板属主都必须
        // 是调用者本人；同属主重复注册仍是替换语义。
        if (!ServerContentRegistry.getInstance().isOwnedBy(registration.contentId(), owner)) {
            LOGGER.warn("[ContentTick] {} tried to register tick template for content '{}' "
                    + "it does not own; rejected", owner.value(), registration.contentId());
            throw new SecurityException("content '" + registration.contentId()
                    + "' is not owned by plugin '" + owner.value()
                    + "'; only the registering plugin may tick it");
        }
        final Template template = new Template(owner, registration);
        final Template[] previous = new Template[1];
        final Template[] rejected = new Template[1];
        this.templates.compute(registration.contentId(), (key, existing) -> {
            if (existing != null && !existing.owner().equals(owner)) {
                rejected[0] = existing;
                return existing;
            }
            previous[0] = existing;
            return template;
        });
        if (rejected[0] != null) {
            LOGGER.warn("[ContentTick] {} tried to take over tick template '{}' owned by {}; rejected",
                    owner.value(), registration.contentId(), rejected[0].owner().value());
            throw new SecurityException("tick template '" + registration.contentId()
                    + "' is owned by plugin '" + rejected[0].owner().value() + "'");
        }
        // Mili end
        if (previous[0] != null) {
            previous[0].cancel();
        }
        template.start();
        LOGGER.info("[ContentTick] {} registered tick template '{}' (period={}t, budget={}ms)",
                owner.value(), registration.contentId(),
                registration.periodTicks(), registration.effectiveBudgetMillis());
        return template;
    }

    @Override
    public int registrationCount() {
        return this.templates.size();
    }

    /**
     * 插件卸载/禁用：清理其全部模板与追踪位置。
     */
    public void onPluginUnloaded(@NotNull final PluginId owner) {
        final List<Template> removed = new ArrayList<>();
        this.templates.entrySet().removeIf(e -> {
            if (e.getValue().owner().equals(owner)) {
                removed.add(e.getValue());
                return true;
            }
            return false;
        });
        for (final Template t : removed) {
            t.cancel();
        }
        if (!removed.isEmpty()) {
            LOGGER.info("[ContentTick] dropped {} tick template(s) of {}", removed.size(), owner.value());
        }
    }

    /** 引擎整体诊断快照（含全部模板的追踪数与孤儿/超预算计数）。 */
    public @NotNull Stats snapshot() {
        long tracked = 0;
        long orphans = this.retiredOrphans.get();
        long overBudget = this.retiredOverBudget.get();
        long failures = this.retiredFailures.get();
        for (final Template t : this.templates.values()) {
            tracked += t.trackedCount();
            orphans += t.orphans();
            overBudget += t.overBudget();
            failures += t.failures();
        }
        return new Stats(this.templates.size(), tracked, orphans, overBudget, failures);
    }

    public record Stats(long templates, long trackedPositions,
                        long orphaned, long overBudget, long failed) {
    }

    // ---- template -------------------------------------------------------

    /**
     * 一个内容 tick 模板 + 其追踪位置集合。实现 {@link ContentTickHandle} 以暴露
     * track / untrack / cancel 与诊断计数。
     */
    private final class Template implements ContentTickHandle {

        private final PluginId owner;
        private final String contentId;
        private final long periodMillis;
        private final long budgetMillis;
        private final ContentTickHandlerRef handler;
        /** 位置匹配谓词：返回 false 的位置本轮跳过，仍保留在追踪集合中。 */
        private final java.util.function.Predicate<ContentTickContext> matcher;

        /** 追踪位置：只保存世界名与坐标，不持有 World 强引用。 */
        private final Set<Pos> tracked = ConcurrentHashMap.newKeySet();

        private volatile CancellableTask cycle;
        private volatile boolean cancelled;
        // Mili start - fix: 连续排期失败计数（成功排期清零，达上限停用模板）
        private final java.util.concurrent.atomic.AtomicInteger consecutiveScheduleFailures =
                new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean retireCounted =
                new java.util.concurrent.atomic.AtomicBoolean();
        // Mili end

        private final java.util.concurrent.atomic.AtomicLong orphanCount =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong overBudgetCount =
                new java.util.concurrent.atomic.AtomicLong();
        private final java.util.concurrent.atomic.AtomicLong failureCount =
                new java.util.concurrent.atomic.AtomicLong();

        /** 包装 handler 以保留原始接口签名。 */
        private interface ContentTickHandlerRef {
            void handle(@NotNull ContentTickContext context) throws ContentOrphanedException;
        }

        Template(@NotNull final PluginId owner, @NotNull final ContentTickRegistration registration) {
            this.owner = owner;
            this.contentId = registration.contentId();
            // Mili start - fix: 周期溢出钳制。periodTicks 是 long，
            // periodTicks * 50 在极大值时溢出为负数，再被 Math.max(1, ...) 钳成
            // 1ms——一个声明「几乎永不 tick」的模板反而变成每毫秒忙循环。
            // 周期上限取 7 天（超出部分钳制并在注册日志中可见 effective period）。
            final long clampedTicks = Math.min(registration.periodTicks(), MAX_PERIOD_TICKS);
            this.periodMillis = Math.max(50L, clampedTicks * 50L);
            // Mili end
            this.budgetMillis = registration.effectiveBudgetMillis();
            this.handler = registration.handler()::tick;
            this.matcher = registration::matches;
        }

        void start() {
            scheduleNext(0L);
        }

        /**
         * Mili start - fix: 排期失败语义。改造前排期抛异常只记一行日志，
         * 模板留在索引里却再无周期任务（假死），failureCount 也不计数；
         * 且 runDelayedCancellable 被拒时返回已取消句柄而非抛异常，
         * 同样被当成排期成功。现在：抛异常、返回已取消/已完成句柄、
         * 或返回 NOOP 句柄都算排期失败——failureCount +1 并立即重试，
         * 连续失败达 {@link #MAX_CONSECUTIVE_SCHEDULE_FAILURES} 次停用模板
         * （取消 + 移出索引 + error 日志），插件可重新注册恢复。
         * 成功排期清零连续失败计数。
         */
        private void scheduleNext(final long delayMillis) {
            if (this.cancelled) return;
            // Mili start - fix(review): 本方法运行在 LMili 异步调度线程（虚拟线程），
            // 提交时无法从调用栈归因到插件；若不显式绑定属主，桥会把任务记为
            // lmili.system —— 插件被禁用后任务仍会继续（不入 TASKS_BY_OWNER、
            // 不受生命周期联锁）。提交前后临时绑定注册时的属主。
            fun.bm.mili.lmili.api.LMili.bindCurrentOwner(this.owner);
            final CancellableTask scheduled;
            try {
                final Scheduler scheduler = Mili.scheduler();
                scheduled = scheduler.runDelayedCancellable(this::runCycle,
                        Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
            } catch (final Throwable t) {
                fun.bm.mili.lmili.api.LMili.clearCurrentOwner();
                if (!this.cancelled) {
                    onScheduleFailure(delayMillis, t.toString());
                }
                return;
            } finally {
                fun.bm.mili.lmili.api.LMili.clearCurrentOwner();
            }
            if (scheduled == null || scheduled == CancellableTask.NONE
                    || scheduled.isCancelled() || scheduled.isDone()) {
                if (!this.cancelled) {
                    onScheduleFailure(delayMillis, "scheduler returned a dead handle");
                }
                return;
            }
            this.cycle = scheduled;
            this.consecutiveScheduleFailures.set(0);
        }

        private void onScheduleFailure(final long delayMillis, @NotNull final String reason) {
            this.failureCount.incrementAndGet();
            final int consecutive = this.consecutiveScheduleFailures.incrementAndGet();
            if (consecutive >= MAX_CONSECUTIVE_SCHEDULE_FAILURES) {
                LOGGER.error("[ContentTick] template '{}' of {} disabled after {} consecutive "
                        + "schedule failures (last: {}); re-register to recover",
                        this.contentId, this.owner.value(), consecutive, reason);
                cancel();
                return;
            }
            LOGGER.warn("[ContentTick] failed to schedule cycle for '{}' ({}/{}): {}; retrying",
                    this.contentId, consecutive, MAX_CONSECUTIVE_SCHEDULE_FAILURES, reason);
            // 退避重试：延迟翻倍封顶 60s。排期本身被拒时重试提交会再次走
            // scheduleNext 并继续计数，递归深度被失败上限 bound 住。
            final long backoff = Math.min(60_000L,
                    Math.max(delayMillis, 1_000L) << Math.min(consecutive, 6));
            scheduleNext(backoff);
        }
        // Mili end

        /**
         * 周期驱动：把当前追踪快照逐条投到各自区块所属区域执行，然后续期。
         * 本方法运行在 LMili 异步调度线程上（虚拟线程），只做投递，不直接触碰世界状态。
         */
        private void runCycle() {
            if (this.cancelled) return;
            // Mili start - fix(review): 同 scheduleNext —— 提交需带插件属主，
            // 否则区块投递会被记成 system（预算/审计丢失，禁用后可继续提交）。
            // Mili start - fix: 固定速率语义 + 异常不断链。改造前周期是
            // 「本轮投递全部完成后固定延迟 periodMillis」（墙钟漂移随负载累积），
            // 且投递循环外抛异常时 scheduleNext 永远到不了、模板假死。
            // 现在以本轮开始时刻为基准续期（本轮耗时从周期中扣除，超期则
            // 跳过错过的拍子、不追赶补发），且无论本轮成败都在 finally 续期。
            final long cycleStartNanos = System.nanoTime();
            fun.bm.mili.lmili.api.LMili.bindCurrentOwner(this.owner);
            try {
                runCycleLocked();
            } catch (final Throwable t) {
                this.failureCount.incrementAndGet();
                LOGGER.warn("[ContentTick] cycle for '{}' failed: {}",
                        this.contentId, t.toString());
            } finally {
                fun.bm.mili.lmili.api.LMili.clearCurrentOwner();
                if (!this.cancelled) {
                    final long elapsedMillis =
                            (System.nanoTime() - cycleStartNanos) / 1_000_000L;
                    scheduleNext(Math.max(0L, this.periodMillis - elapsedMillis));
                }
            }
            // Mili end
        }

        private void runCycleLocked() {
            final Scheduler scheduler = Mili.scheduler();
            final List<Pos> snapshot;
            synchronized (this.tracked) {
                snapshot = List.copyOf(this.tracked);
            }
            for (final Pos pos : snapshot) {
                if (this.cancelled) return;
                final World world = Bukkit.getWorld(pos.worldName());
                if (world == null) {
                    orphan(pos, ContentOrphanedException.Reason.WORLD_UNLOADED);
                    continue;
                }
                try {
                    scheduler.forChunk(world, pos.chunkX(), pos.chunkZ())
                            .runAt(world, pos.chunkX(), pos.chunkZ(), ctx -> tickOne(pos, world));
                } catch (final Throwable t) {
                    // 提交被拒（属主被禁用/超配额等）：计入失败，等待下一轮重试。
                    // BlockScheduler.runAt 按 API 契约传播 SecurityException，
                    // 因此这里能真实计数（改造前异常被适配层吞掉，恒为 0）。
                    this.failureCount.incrementAndGet();
                }
            }
        }

        /**
         * 单条目执行：校验位置有效性、执行处理器、按耗时记超预算。
         * 运行在目标区块所属区域的 tick 线程上。
         */
        private void tickOne(@NotNull final Pos pos, @NotNull final World world) {
            if (this.cancelled) return;
            if (!world.isChunkLoaded(pos.chunkX(), pos.chunkZ())) {
                orphan(pos, ContentOrphanedException.Reason.CHUNK_UNLOADED);
                return;
            }
            final ContentTickContext context =
                    new ContentTickContext(world, pos.x(), pos.y(), pos.z(), this.contentId);
            // 内容已被替换/破坏时谓词返回 false：本轮不执行，位置保持追踪，
            // 插件无需在每次破坏时手动 untrack。
            if (!this.matcher.test(context)) {
                return;
            }
            final long start = System.nanoTime();
            try {
                this.handler.handle(context);
            } catch (final ContentOrphanedException e) {
                orphan(pos, mapReason(e.getReason()));
                return;
            } catch (final Throwable t) {
                this.failureCount.incrementAndGet();
                LOGGER.warn("[ContentTick] handler '{}' failed at {}: {}",
                        this.contentId, pos, t.toString());
                return;
            }
            final long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            if (elapsedMs > this.budgetMillis) {
                this.overBudgetCount.incrementAndGet();
            }
        }

        private void orphan(@NotNull final Pos pos, @NotNull final ContentOrphanedException.Reason reason) {
            if (this.tracked.remove(pos)) {
                this.orphanCount.incrementAndGet();
            }
        }

        private static ContentOrphanedException.Reason mapReason(@NotNull final ContentOrphanedException.Reason r) {
            return switch (r) {
                case REMOVED -> ContentOrphanedException.Reason.REMOVED;
                case CHUNK_UNLOADED -> ContentOrphanedException.Reason.CHUNK_UNLOADED;
                case WORLD_UNLOADED -> ContentOrphanedException.Reason.WORLD_UNLOADED;
                default -> ContentOrphanedException.Reason.OTHER;
            };
        }

        // ---- ContentTickHandle ------------------------------------------

        @Override
        public @NotNull String contentId() {
            return this.contentId;
        }

        @Override
        public void track(@NotNull final World world, final int x, final int y, final int z) {
            Objects.requireNonNull(world, "world");
            if (this.cancelled) return;
            this.tracked.add(new Pos(world.getName(), x, y, z));
        }

        @Override
        public void untrack(@NotNull final World world, final int x, final int y, final int z) {
            Objects.requireNonNull(world, "world");
            this.tracked.remove(new Pos(world.getName(), x, y, z));
        }

        @Override
        public int trackedCount() {
            return this.tracked.size();
        }

        @Override
        public boolean cancel() {
            // Mili start - fix: 首次取消时把计数转入引擎累计（见 retired* 字段）
            if (this.retireCounted.compareAndSet(false, true)) {
                ContentTickEngine.this.retiredOrphans.addAndGet(this.orphanCount.get());
                ContentTickEngine.this.retiredOverBudget.addAndGet(this.overBudgetCount.get());
                ContentTickEngine.this.retiredFailures.addAndGet(this.failureCount.get());
            }
            // Mili end
            this.cancelled = true;
            // 从引擎索引中移除，避免已取消模板继续计入 registrationCount/snapshot；
            // 仅当映射仍指向本实例时才删除，防止误删同 id 的后续注册。
            ContentTickEngine.this.templates.remove(this.contentId, this);
            final CancellableTask c = this.cycle;
            boolean ok = false;
            if (c != null) {
                ok = c.cancel();
            }
            this.tracked.clear();
            return ok || c == null;
        }

        @Override
        public boolean isCancelled() {
            return this.cancelled;
        }

        @Override
        public boolean isDone() {
            return this.cancelled;
        }

        long orphans() { return this.orphanCount.get(); }
        long overBudget() { return this.overBudgetCount.get(); }
        long failures() { return this.failureCount.get(); }

        @NotNull PluginId owner() { return this.owner; }
    }

    private record Pos(@NotNull String worldName, int x, int y, int z) {

        int chunkX() { return x >> 4; }
        int chunkZ() { return z >> 4; }

        @Override
        public String toString() {
            return worldName + " (" + x + ',' + y + ',' + z + ")";
        }
    }

    /**
     * 解析并校验提交属主：必须是已注册且当前允许调度的插件身份。
     */
    private static @NotNull PluginId requireOwner(@NotNull final String action) {
        PluginId owner = LMili.currentOwner();
        if (owner == null) {
            owner = PluginScopeRegistry.getInstance().resolveCallerPlugin().orElse(null);
        }
        if (owner == null || owner.equals(LMili.SYSTEM_OWNER_ID)) {
            throw new SecurityException("content " + action + " must be attributed to a "
                    + "registered plugin identity (call from plugin code or bind the owner)");
        }
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null || !ctx.identity().status().canSchedule()) {
            throw new SecurityException("plugin '" + owner.value() + "' cannot " + action
                    + ": status=" + (ctx == null ? "unregistered" : ctx.identity().status()));
        }
        return owner;
    }
}
