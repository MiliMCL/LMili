package fun.bm.mili.lmili.utils.thread;

import io.papermc.paper.threadedregions.RegionizedServer;
import net.minecraft.server.level.ServerLevel;

/**
 * 把「必须在区块/实体属主 region tick 线程执行」的操作投递到正确的执行上下文。
 *
 * <p>背景：26.2 起 moonrise 对 {@code CraftWorld#unloadChunk0}、{@code CraftEntity#getHandle}
 * 等路径强制 {@code TickThread.ensureTickThread} 校验 —— 调用线程必须拥有目标区块的
 * region（{@code getCurrentRegion() != null}）。而 LMili 的全局 tick 队列（
 * {@code BukkitSchedulerBridge} 的 sync 语义）运行在不归属任何 region 的 worker 上，
 * 在这些线程上直接做区块/实体状态访问会被拒绝并打印 ERROR + 完整栈。</p>
 *
 * <p>本类走 Folia/LMili 自己的区域任务队列（{@code queueOrExecuteTickTask}）：若当前线程
 * 已是属主线程则内联执行，否则排队到目标区块所属 region 的下一 tick 执行。</p>
 */
public final class RegionTickTasks {

    @FunctionalInterface
    public interface Dispatcher {
        void dispatch(ServerLevel level, int chunkX, int chunkZ, Runnable action);
    }

    private static volatile Dispatcher dispatcher =
            (level, chunkX, chunkZ, action) ->
                    RegionizedServer.getInstance().taskQueue.queueOrExecuteTickTask(
                            level, chunkX, chunkZ, action);

    private RegionTickTasks() {}

    /**
     * 替换派发通道（仅供单测使用；生产永远走区域任务队列）。
     */
    public static void setDispatcher(final Dispatcher replacement) {
        dispatcher = replacement;
    }

    public static Dispatcher dispatcher() {
        return dispatcher;
    }

    /**
     * 把操作交给拥有该区块的 region tick 线程执行。
     *
     * <p>失败（调度设施不可用、region 已销毁等）时静默放弃本次操作 —— 调用方必须把
     * 这种情况视为「本轮跳过」，而不是回退到当前线程执行。</p>
     */
    public static void dispatch(final ServerLevel level, final int chunkX, final int chunkZ,
                                final Runnable action) {
        try {
            dispatcher.dispatch(level, chunkX, chunkZ, action);
        } catch (final Throwable t) {
            // 尽力而为：拿不到属主线程上下文时不能冒险在错误线程执行区块/实体操作
        }
    }
}
