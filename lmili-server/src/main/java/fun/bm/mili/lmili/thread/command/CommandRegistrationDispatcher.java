package fun.bm.mili.lmili.thread.command;

import com.mojang.logging.LogUtils;
import io.papermc.paper.threadedregions.RegionizedServer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandMap;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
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
 *       启动）时在调用线程内联执行。所有实际 {@code registerAll} 都经同一把
 *       执行锁串行化，不同线程内联也不会并发写命令树。</li>
 *   <li>调度器就绪信号 {@link #onSchedulerReady()} 仍会 flush 任何残留队列项
 *       （正常路径下 enqueue 已同步完成，残留只来自异常路径）。</li>
 * </ul>
 *
 * <h3>生命周期</h3>
 * <p>插件卸载时其未执行的注册项被丢弃（{@link #drop(String)}），避免插件禁用后命令仍被
 * 注册。插件侧调用方式不变（仍为 {@code commandMap.registerAll}），仅调用时机被派发，
 * 属于 server-side 内部行为，<b>不新增公开 API</b>。</p>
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

    /** 已成功派发的注册批次数（诊断）。 */
    private static final LongAdder DISPATCHED = new LongAdder();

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
                || ca.spottedleaf.moonrise.common.util.TickThread.isTickThread()
                || ca.spottedleaf.moonrise.common.util.TickThread.isShutdownThread()
                || !fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge.isReady();
        if (inlineCaller) {
            flushInternal(true);
            ensureExecuted(pending);
        } else {
            flushInternal(false);
            awaitExecuted(pending);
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
                ensureExecuted(pending);
            }
        } catch (final InterruptedException e) {
            interrupted = true;
            ensureExecuted(pending);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 保证该注册项已执行：若尚未被任何线程认领则在当前线程内联执行；
     * 若已被认领（正在另一线程执行中）则等其完成 -- 等待对象是正在运行的
     * registerAll 本身而非队列，不存在等 tick 的死锁环。
     */
    private static void ensureExecuted(final @NotNull Pending pending) {
        if (pending.done().getCount() == 0L) {
            return;
        }
        if (pending.claimed().compareAndSet(false, true)) {
            executeClaimed(pending);
            return;
        }
        boolean interrupted = false;
        try {
            // Claimed by a thread actively executing (or by drop()): bounded
            // by that registerAll, but keep a timeout so a wedged executor
            // cannot hang plugin enable forever.
            if (!pending.done().await(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOGGER.warn("[CommandRegistration] registration for {} claimed but not finished within {}s",
                        pending.owner(), WAIT_TIMEOUT_SECONDS);
            }
        } catch (final InterruptedException e) {
            interrupted = true;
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

    private static void flushInternal(final boolean forceInline) {
        if (!FLUSHING.compareAndSet(false, true)) {
            // Another thread is flushing; enqueue() callers still guarantee
            // their own item via ensureExecuted/awaitExecuted, so returning
            // here cannot leave a caller with an unregistered command.
            return;
        }
        try {
            final List<Pending> batch = new ArrayList<>();
            Pending pending;
            while ((pending = PENDING.poll()) != null) {
                batch.add(pending);
            }
            if (batch.isEmpty()) {
                return;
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
        } finally {
            FLUSHING.set(false);
            // 释放窗口期内新入队的条目：继续排空（通常为空，代价极低）
            if (!PENDING.isEmpty()) {
                flushInternal(forceInline);
            }
        }
    }

    /** 认领并执行；已被认领（内联兜底/丢弃/全局任务先到）则直接返回。 */
    private static void execute(final @NotNull Pending item) {
        if (item.claimed().compareAndSet(false, true)) {
            executeClaimed(item);
        }
    }

    private static void executeClaimed(final @NotNull Pending item) {
        EXECUTE_LOCK.lock();
        try {
            item.commandMap().registerAll(item.fallbackPrefix(), item.commands());
            DISPATCHED.increment();
            LOGGER.debug("[CommandRegistration] registered {} command(s) for {} on {}",
                    item.commands().size(), item.owner(), Thread.currentThread().getName());
        } catch (final Throwable t) {
            LOGGER.warn("[CommandRegistration] registration failed for {}",
                    item.owner(), t);
        } finally {
            EXECUTE_LOCK.unlock();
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
                it.remove();
                // Claim + release any enqueue() waiter: this batch will
                // never register, and a later flush must not resurrect it.
                if (p.claimed().compareAndSet(false, true)) {
                    p.done().countDown();
                }
                dropped++;
            }
        }
        if (dropped > 0) {
            LOGGER.info("[CommandRegistration] dropped {} pending registration(s) for unloaded plugin {}",
                    dropped, bukkitPluginName);
        }
        return dropped;
    }

    /** @return 仍在队列中（未派发）的注册批次数。 */
    public static int pendingCount() {
        return PENDING.size();
    }

    /** @return 已派发执行的注册批次数（诊断用）。 */
    public static long dispatchedCount() {
        return DISPATCHED.sum();
    }

    private record Pending(@NotNull String owner,
                           @NotNull CommandMap commandMap,
                           @NotNull String fallbackPrefix,
                           @NotNull List<Command> commands,
                           @NotNull CountDownLatch done,
                           @NotNull AtomicBoolean claimed) {
        Pending(final @NotNull String owner,
                final @NotNull CommandMap commandMap,
                final @NotNull String fallbackPrefix,
                final @NotNull List<Command> commands) {
            this(owner, commandMap, fallbackPrefix, commands, new CountDownLatch(1), new AtomicBoolean(false));
        }
    }
}
