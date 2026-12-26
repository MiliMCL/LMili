package fun.bm.mili.lmili.thread.command;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 指令注册通道 —— 把<b>所有插件</b>的命令注册（{@code plugin.yml} 解析出的
 * {@link Command} 列表）从"插件 enable 当场执行"改为<b>统一调度派发</b>。
 *
 * <h3>背景（用户痛点）</h3>
 * <p>插件加载可能早于统一调度就绪：{@code STARTUP} 阶段 enable 插件时
 * {@code PluginSchedulerBridge} 尚未 init，而 Paper 会在 {@code enablePlugin} 里
 * <b>同步</b>执行 {@code commandMap.registerAll(...)}。此刻命令树的其它写入者
 * （LMili 自有命令注册、其它插件、brigadier 广播）可能正在并发操作同一棵 dispatcher，
 * 表现为"指令异常"。</p>
 *
 * <h3>做法</h3>
 * <ul>
 *   <li>注册动作先进入本队列（任意线程可调用，无锁）。</li>
 *   <li><b>同步完成保证</b>：{@link #enqueue} 返回时注册已执行完毕，调用方紧接着
 *       {@code getCommand(name)} 不会拿到 null（插件 onEnable 的既有假设）。实现按
 *       调用线程分流，见 enqueue 注释：primary/global 线程内联执行；普通异步线程
 *       投递全局 tick 线程后阻塞等待完成；tick 线程（等待全局线程可能与 region
 *       tick 互等死锁）与调度器未就绪（全局队列可能尚未开始 drain，等待会卡住
 *       启动）时在调用线程内联执行。异步 flush 在飞时 tick 线程的注册项可能被
 *       一并投递到全局队列：此类 tick 来源项全局线程不认领，留给 tick 线程
 *       直接同步注册；tick 线程等他人认领/等执行锁均为有界等待，超时抛
 *       {@link IllegalStateException} 并打 error 日志，绝不静默返回未注册。
 *       所有实际 {@code registerAll} 都经同一把执行锁串行化，不同线程内联
 *       也不会并发写命令树。</li>
 *   <li>调度器就绪信号 {@link #onSchedulerReady()} 仍会 flush 任何残留队列项
 *       （正常路径下 enqueue 已同步完成，残留只来自异常路径）。</li>
 * </ul>
 *
 * <h3>生命周期</h3>
 * <p>插件卸载时其未执行的注册项被丢弃（{@link #drop(String)}），包括已派发到全局
 * tick 线程但尚未执行的项（IN_FLIGHT 注册表 + tombstone，执行前检查），避免插件
 * 禁用后命令仍被注册。{@code registerAll} 失败会被记录（{@link #lastFailure} /
 * {@link #failureCount}），且同步 {@link #enqueue} 直接抛出
 * {@link IllegalStateException} 告知调用方，不静默吞掉。插件侧调用方式不变
 * （仍为 {@code commandMap.registerAll}），仅调用时机被派发，属于 server-side
 * 内部行为，<b>不新增公开 API</b>。</p>
 */
public final class CommandRegistrationDispatcher {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 待注册的指令批次（跨线程无锁队列）。 */
    private static final ConcurrentLinkedQueue<Pending> PENDING = new ConcurrentLinkedQueue<>();

    /** flush 重入保护（避免同一批次被重复投递）。 */
    private static final AtomicBoolean FLUSHING = new AtomicBoolean(false);

    /** 串行化所有实际 registerAll（内联与全局线程执行共用同一把锁）。 */
    private static final ReentrantLock EXECUTE_LOCK = new ReentrantLock();

    /** 异步线程等待全局 tick 线程执行注册的上限；超时后改为内联执行兜底。 */
    private static final long WAIT_TIMEOUT_SECONDS = 30L;

    /**
     * tick 线程有界等待上限（等他人认领的注册完成 / 等执行锁）。
     * 全局线程可能反过来等 region tick 结束，tick 线程在此无界
     * 等待即互等死锁；超时抛错告知调用方，不静默。
     */
    private static final long TICK_WAIT_SECONDS = 5L;

    /** 已成功派发的注册批次数（诊断）。 */
    private static final LongAdder DISPATCHED = new LongAdder();

    /**
     * Mili fix(review2-6, B 版整合): 已派发未执行项注册表。flush 把批次
     * 从 PENDING 取走后（内联执行队列或投到全局 tick 线程），旧 drop()
     * 只能删 PENDING 里的项，已派发的 lambda 仍会在插件卸载后注册命令。
     * 现在批次一离开 PENDING 即登记到 IN_FLIGHT，drop() 对其打
     * tombstone，executeClaimed 在执行锁内、registerAll 前检查；
     * 执行完毕（或被丢弃结算）后移除。
     */
    private static final Set<Pending> IN_FLIGHT =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** Mili fix(review2-9, B 版整合): registerAll 失败记录（owner -> 最近失败）。 */
    private static final ConcurrentHashMap<String, Throwable> LAST_FAILURES =
            new ConcurrentHashMap<>();
    private static final LongAdder FAILURES = new LongAdder();

    private CommandRegistrationDispatcher() {}

    /**
     * 排队一次命令注册。
     *
     * @param plugin         归属插件（用于卸载时丢弃；取其 {@code getName()}）
     * @param commandMap     目标命令映射（Paper 的 {@code CraftCommandMap}）
     * @param fallbackPrefix 命令回退前缀（通常为插件名）
     * @param commands       待注册命令（非空才入队）
     */
    public static void enqueue(final @NotNull Plugin plugin,
                               final @NotNull CommandMap commandMap,
                               final @NotNull String fallbackPrefix,
                               final @NotNull List<Command> commands) {
        if (commands == null || commands.isEmpty()) return;
        final String owner = plugin == null ? fallbackPrefix : plugin.getName();
        final Pending pending = new Pending(owner, commandMap, fallbackPrefix, List.copyOf(commands));
        // tick 来源标记须在入队前设置：异步 flush 可能抢先把本项
        // 投递到全局队列，全局线程据此不认领（见 execute）。
        final boolean tickCaller = ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()
                || ca.spottedleaf.moonrise.common.util.TickThread.isShutdownThread();
        pending.tickOrigin = tickCaller;
        PENDING.add(pending);
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debug("[CommandRegistration] queued {} command(s) for {}", commands.size(), owner);
        }
        // Synchronous-completion guarantee: onEnable runs right after this
        // and expects getCommand() to resolve, whichever thread enabled the
        // plugin. Route by caller thread, avoiding every wait cycle:
        //  - primary/global thread: inline (Paper's registerAll semantics).
        //  - tick thread (region/slice worker): inline. Blocking here to
        //    wait for the global tick thread can deadlock -- global tick
        //    may in turn wait on this region's tick to finish.
        //  - scheduler not ready: inline. The global queue may not drain
        //    yet during startup, and the enabling thread may be the one
        //    startup is waiting on; registration itself needs no scheduler.
        //  - any other (async) thread with the scheduler ready: dispatch
        //    to the global tick thread (the global serial point) and block
        //    until it has executed. This thread is not one tick waits on,
        //    so waiting cannot deadlock; a generous timeout plus inline
        //    fallback covers a stalled/shutting-down global tick.
        // Inline execution from several threads is still serialized by
        // EXECUTE_LOCK inside execute().
        final boolean inlineCaller = org.bukkit.Bukkit.isPrimaryThread()
                || RegionizedServer.isGlobalTickThread()
                || tickCaller
                || !fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge.isReady();
        if (inlineCaller) {
            try {
                flushInternal(true);
            } catch (final Throwable flushFailure) {
                // flush 异常时本项可能已被投递全局队列却无人 ensure：
                // 清 tick 来源标记，让全局任务可认领执行，不 stranded；
                // 异常本身照常抛给调用方，不静默。
                pending.tickOrigin = false;
                throw flushFailure;
            }
            // 异步 flush 在飞时 flushInternal 直接返回、本项可能已在
            // 全局队列中：ensureExecuted 在 tick 线程直接认领同步
            // 注册（全局线程对 tick 来源项不认领），不等待全局。
            ensureExecuted(pending, tickCaller);
        } else {
            flushInternal(false);
            awaitExecuted(pending);
        }
        // Mili fix(review2-9, B 版整合): 本实现所有 enqueue 路径都是同步
        // 完成（内联或等待全局线程），registerAll 失败必须告知调用方 ——
        // 只打 warn 会让插件以为命令已注册、onEnable 里 getCommand 拿到
        // 半成品。被 drop() 丢弃的项 failure 为 null，不抛。等待
        // 超时由 ensureExecuted 直接抛错，不会走到这里静默返回。
        if (pending.failure != null) {
            throw new IllegalStateException(
                    "Command registration failed for " + owner, pending.failure);
        }
    }

    /**
     * 等待已投递到全局 tick 线程的注册执行完毕；超时/中断则内联兜底执行，
     * 保证 enqueue 返回时 getCommand() 可解析。
     */
    private static void awaitExecuted(final @NotNull Pending pending) {
        boolean interrupted = false;
        try {
            if (!pending.done().await(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.warn("[CommandRegistration] global tick thread did not register commands for {} within {}s; "
                        + "registering inline on {}", pending.owner(), WAIT_TIMEOUT_SECONDS,
                        Thread.currentThread().getName());
                ensureExecuted(pending, false);
            }
        } catch (final InterruptedException e) {
            interrupted = true;
            ensureExecuted(pending, false);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 保证该注册项已执行：若尚未被任何线程认领则在当前线程内联执行
     * （tick 线程即直接同步注册，不等全局队列）；若已被认领则有界
     * 等待其完成，超时抛 {@link IllegalStateException} —— 旧实现
     * 30s 超时只打 warn 就返回，enqueue 调用方以为已注册、实际
     * getCommand 拿不到，且认领方若在等 region tick 即互等死锁
     * 直到超时。tick 线程等待上限更短（{@link #TICK_WAIT_SECONDS}）。
     */
    private static void ensureExecuted(final @NotNull Pending pending,
                                       final boolean tickCaller) {
        if (pending.done().getCount() == 0L) {
            return;
        }
        if (pending.claimed().compareAndSet(false, true)) {
            executeClaimed(pending);
            return;
        }
        final long waitSeconds = tickCaller ? TICK_WAIT_SECONDS : WAIT_TIMEOUT_SECONDS;
        boolean interrupted = false;
        try {
            if (!pending.done().await(waitSeconds, TimeUnit.SECONDS)) {
                LOGGER.error("[CommandRegistration] registration for {} claimed by another "
                                + "thread but not finished within {}s on {}; failing enqueue "
                                + "instead of returning with commands unregistered",
                        pending.owner(), waitSeconds, Thread.currentThread().getName());
                throw new IllegalStateException("Command registration for " + pending.owner()
                        + " was claimed by another thread and did not finish within "
                        + waitSeconds + "s; commands may not be registered");
            }
        } catch (final InterruptedException e) {
            interrupted = true;
            if (pending.done().getCount() != 0L) {
                LOGGER.error("[CommandRegistration] interrupted waiting for registration of {} "
                        + "claimed by another thread; failing enqueue", pending.owner());
                throw new IllegalStateException("Interrupted waiting for command registration of "
                        + pending.owner() + "; commands may not be registered", e);
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 调度器就绪回调（由 {@code PluginSchedulerBridge.init} 调用）：把启动期积压的
     * 注册项一次性派发掉。幂等；队列空时无副作用。
     */
    public static void onSchedulerReady() {
        if (PENDING.isEmpty()) return;
        LOGGER.info("[CommandRegistration] scheduler ready, dispatching {} pending registration(s)",
                PENDING.size());
        flush();
    }

    /**
     * 把当前队列排空并逐条投到全局 tick 线程执行。
     * 并发安全：多线程同时调用只会有一方真正 flush。
     */
    public static void flush() {
        // Public flush keeps the old routing: inline on primary/global,
        // otherwise dispatch to the global tick thread. enqueue() uses
        // flushInternal directly when it needs a stronger guarantee.
        flushInternal(org.bukkit.Bukkit.isPrimaryThread()
                || RegionizedServer.isGlobalTickThread());
    }

    /**
     * Mili fix(review2-10, B 版整合): while 循环排空而非 finally 递归
     * flush —— 旧递归在持续入队时栈深度随批次增长。释放 FLUSHING 后
     * 复查队列：释放窗口期内新入队的条目由本线程重新认领继续排空，
     * 若已被其它 flush 线程认领则直接返回（其循环会排空）。forceInline
     * 在整个循环内不变，防死锁路由与递归版一致。
     */
    private static void flushInternal(final boolean forceInline) {
        if (!FLUSHING.compareAndSet(false, true)) {
            // Another thread is flushing; enqueue() callers still guarantee
            // their own item via ensureExecuted/awaitExecuted, so returning
            // here cannot leave a caller with an unregistered command.
            return;
        }
        boolean holding = true;
        try {
            while (true) {
                final List<Pending> batch = new ArrayList<>();
                Pending pending;
                while ((pending = PENDING.poll()) != null) {
                    batch.add(pending);
                    // Mili start - fix(review): poll 出队后立即登记 IN_FLIGHT，
                    // 消除「已出 PENDING、未入 IN_FLIGHT」的窗口 —— 否则该瞬间
                    // drop() 两处都扫不到这条，已卸载插件的命令仍会被注册。
                    IN_FLIGHT.add(pending);
                    // Mili end
                }
                if (batch.isEmpty()) {
                    FLUSHING.set(false);
                    holding = false;
                    if (PENDING.isEmpty()
                            || !FLUSHING.compareAndSet(false, true)) {
                        return;
                    }
                    holding = true;
                    continue;
                }
                // Bukkit semantics: plugin.yml commands must be registered BEFORE
                // onEnable runs (plugins call getCommand(name).setExecutor(...)
                // inside onEnable, e.g. ViaVersion), so inline batches execute
                // here in FIFO order; dispatched batches are awaited by their
                // enqueue() caller. Either way registerAll runs under
                // EXECUTE_LOCK, serialized against every other batch.
                if (forceInline) {
                    for (final Pending item : batch) {
                        execute(item);
                    }
                } else {
                    final RegionizedServer server = RegionizedServer.getInstance();
                    for (final Pending item : batch) {
                        server.addTask(() -> execute(item));
                    }
                }
                LOGGER.info("[CommandRegistration] {} {} registration batch(es)",
                        forceInline ? "registered inline" : "dispatched to the global tick thread",
                        batch.size());
                // 循环继续排空 flush 期间新入队的条目（review2-10）。
            }
        } finally {
            // holding 为 false 时 FLUSHING 已释放（可能已被其它线程认领），
            // 不得再 set(false) 踩掉对方的 flush 保护。
            if (holding) {
                FLUSHING.set(false);
            }
        }
    }

    /** 认领并执行；已被认领（内联兜底/丢弃/全局任务先到）则直接返回。 */
    private static void execute(final @NotNull Pending item) {
        if (item.tickOrigin && RegionizedServer.isGlobalTickThread()
                && item.done().getCount() != 0L) {
            // tick 来源项被异步 flush 一并投递到全局队列：全局线程
            // 不认领，留给 tick 线程 ensureExecuted 直接同步注册。
            // 若全局认领后等执行锁、tick 线程又等本项完成，而全局
            // tick 本身可能等 region tick —— 三方互等。tick 调用方
            // 就在 enqueue 栈上，必然会 ensure 本项，不会 stranded
            // （flush 异常路径已清标记，见 enqueue）。
            return;
        }
        if (item.claimed().compareAndSet(false, true)) {
            executeClaimed(item);
        } else if (item.done().getCount() == 0L) {
            // 已被内联兜底执行完或被 drop() 结算，本次派发是重复到达：
            // 清掉 IN_FLIGHT 登记，避免泄漏与 drop() 误计。认领中未结算
            // （done 未归零）则保留登记，drop() 仍可打 tombstone，执行方
            // 的 executeClaimed finally 会移除。
            IN_FLIGHT.remove(item);
        }
    }

    private static void executeClaimed(final @NotNull Pending item) {
        // tick 线程等执行锁必须有界：持锁方（全局/异步线程的
        // registerAll）可能反过来等 region tick，无界 lock() 即
        // 互等死锁。超时记录 failure 并结算 latch，enqueue 调用方
        // 据此抛错，不静默。非 tick 线程无此互等环，保持 lock()。
        final boolean tickThread = ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()
                || ca.spottedleaf.moonrise.common.util.TickThread.isShutdownThread();
        boolean locked = false;
        try {
            if (tickThread) {
                try {
                    locked = EXECUTE_LOCK.tryLock(TICK_WAIT_SECONDS, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    locked = false;
                }
                if (!locked) {
                    final IllegalStateException failure = new IllegalStateException(
                            "Timed out after " + TICK_WAIT_SECONDS + "s waiting for the command "
                                    + "registration lock on tick thread "
                                    + Thread.currentThread().getName()
                                    + "; commands for " + item.owner() + " not registered");
                    item.failure = failure;
                    LAST_FAILURES.put(item.owner(), failure);
                    FAILURES.increment();
                    LOGGER.error("[CommandRegistration] {}", failure.getMessage());
                    return;
                }
            } else {
                EXECUTE_LOCK.lock();
                locked = true;
            }
            // Mili fix(review2-6, B 版整合): 执行前检查 tombstone（在锁内，
            // 等锁期间被 drop() 打标也能拦住）—— 插件已卸载则跳过注册，
            // 不给已禁用插件留命令。已越过此检查正在 registerAll 的项
            // 无法撤回，与 B 版口径一致。
            if (item.dropped) {
                LOGGER.info("[CommandRegistration] skipped registration for unloaded plugin {} "
                        + "(dropped after dispatch)", item.owner());
                return;
            }
            item.commandMap().registerAll(item.fallbackPrefix(), item.commands());
            DISPATCHED.increment();
            LOGGER.debug("[CommandRegistration] registered {} command(s) for {} on {}",
                    item.commands().size(), item.owner(), Thread.currentThread().getName());
        } catch (final Throwable t) {
            // Mili fix(review2-9, B 版整合): 失败记录 + 计数；同步 enqueue
            // 由调用方抛出告知，事后可经 lastFailure(owner) 查询。
            item.failure = t;
            LAST_FAILURES.put(item.owner(), t);
            FAILURES.increment();
            LOGGER.warn("[CommandRegistration] registration failed for {}",
                    item.owner(), t);
        } finally {
            IN_FLIGHT.remove(item);
            if (locked) {
                EXECUTE_LOCK.unlock();
            }
            item.done().countDown();
        }
    }

    /**
     * 丢弃某插件尚未执行的注册项（插件卸载时调用）。
     *
     * @return 丢弃的批次数
     */
    public static int drop(final @NotNull String bukkitPluginName) {
        if (bukkitPluginName == null) return 0;
        int dropped = 0;
        for (final Iterator<Pending> it = PENDING.iterator(); it.hasNext(); ) {
            final Pending p = it.next();
            if (bukkitPluginName.equals(p.owner())) {
                p.dropped = true;
                it.remove();
                // Claim + release any enqueue() waiter: this batch will
                // never register, and a later flush must not resurrect it.
                // If already claimed (inline fallback executing), the
                // executor sees the tombstone under EXECUTE_LOCK and
                // counts the latch down itself.
                if (p.claimed().compareAndSet(false, true)) {
                    p.done().countDown();
                    IN_FLIGHT.remove(p);
                }
                dropped++;
            }
        }
        // Mili fix(review2-6, B 版整合): 已派发未执行项打 tombstone，
        // executeClaimed 执行前检查后跳过并结算 latch；此处不认领，
        // 避免与执行方的结算重复。已结算的残留登记顺手清掉不计数。
        for (final Pending p : IN_FLIGHT) {
            if (!bukkitPluginName.equals(p.owner())) {
                continue;
            }
            if (p.done().getCount() == 0L) {
                IN_FLIGHT.remove(p);
            } else if (!p.dropped) {
                p.dropped = true;
                dropped++;
            }
        }
        if (dropped > 0) {
            LOGGER.info("[CommandRegistration] dropped {} pending/in-flight registration(s) "
                    + "for unloaded plugin {}", dropped, bukkitPluginName);
        }
        return dropped;
    }

    /** @return 该插件最近一次 registerAll 失败（无则 null，review2-9）。 */
    public static Throwable lastFailure(final @NotNull String owner) {
        return owner == null ? null : LAST_FAILURES.get(owner);
    }

    /** @return registerAll 累计失败批次数（诊断）。 */
    public static long failureCount() {
        return FAILURES.sum();
    }

    /** @return 仍在队列中（未派发）的注册批次数。 */
    public static int pendingCount() {
        return PENDING.size();
    }

    /** @return 已派发执行的注册批次数（诊断用）。 */
    public static long dispatchedCount() {
        return DISPATCHED.sum();
    }

    private static final class Pending {
        private final String owner;
        private final CommandMap commandMap;
        private final String fallbackPrefix;
        private final List<Command> commands;
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean claimed = new AtomicBoolean(false);
        /** tombstone：drop() 打标，executeClaimed 检查（review2-6）。 */
        volatile boolean dropped;
        /** tick 线程来源：全局线程不认领，tick 线程直接同步注册。 */
        volatile boolean tickOrigin;
        /** registerAll 失败（review2-9，同步 enqueue 抛出）。 */
        volatile Throwable failure;

        Pending(final @NotNull String owner,
                final @NotNull CommandMap commandMap,
                final @NotNull String fallbackPrefix,
                final @NotNull List<Command> commands) {
            this.owner = owner;
            this.commandMap = commandMap;
            this.fallbackPrefix = fallbackPrefix;
            this.commands = commands;
        }

        String owner() { return owner; }
        CommandMap commandMap() { return commandMap; }
        String fallbackPrefix() { return fallbackPrefix; }
        List<Command> commands() { return commands; }
        CountDownLatch done() { return done; }
        AtomicBoolean claimed() { return claimed; }
    }
}
