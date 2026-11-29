package fun.bm.mili.chunk.phase;

import fun.bm.mili.lmili.utils.thread.RegionTickTasks;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 LifecyclePhase 的区块卸载线程守卫（修复线上 22,225 条
 * "Cannot unload chunk asynchronously" ERROR 刷屏）。
 *
 * <p>背景：{@code CraftWorld#unloadChunk0} 在 moonrise 补丁下要求调用线程是拥有该
 * chunk 的 region tick 线程；而 MiliChunkSystem 的周期 tick 运行在 LMili 的全局 tick
 * 队列上（不归属任何 region），直接调用会被拒绝并打印 ERROR + 完整栈。</p>
 *
 * <p>本测试通过包私有的 {@link RegionTickDispatcher} 钩子替换真实区域队列，直接针对
 * 修复点 {@code unloadChunkSafely} 验证：</p>
 * <ol>
 *   <li>不在属主线程时不再直接 {@code chunk.unload}，而是把动作转发给属主 region；</li>
 *   <li>被转发的任务体执行时才发生真正的卸载；</li>
 *   <li>force-loaded / 未加载的区块不产生投递。</li>
 * </ol>
 */
final class LifecyclePhaseChunkUnloadTest {

    private static final AtomicReference<RegionTickTasks.Dispatcher> PREVIOUS = new AtomicReference<>();

    @AfterEach
    void restoreDispatcher() {
        final RegionTickTasks.Dispatcher prev = PREVIOUS.getAndSet(null);
        if (prev != null) {
            RegionTickTasks.setDispatcher(prev);
        }
    }

    private static Method unloadChunkSafely() throws NoSuchMethodException {
        final Method m = LifecyclePhase.class.getDeclaredMethod("unloadChunkSafely", Chunk.class);
        m.setAccessible(true);
        return m;
    }

    private static void invoke(final LifecyclePhase phase, final Chunk chunk) {
        try {
            unloadChunkSafely().invoke(phase, chunk);
        } catch (final Exception e) {
            fail("unloadChunkSafely 调用失败", e);
        }
    }

    /** 捕获型假派发器：executeInline=false 时只记录不执行（模拟任务排队到下一 tick）。 */
    private static final class FakeDispatcher implements RegionTickTasks.Dispatcher {
        int dispatches;
        Runnable captured;
        boolean executeInline;

        FakeDispatcher(final boolean executeInline) {
            this.executeInline = executeInline;
        }

        @Override
        public void dispatch(final ServerLevel level, final int chunkX, final int chunkZ, final Runnable action) {
            this.dispatches++;
            this.captured = action;
            if (this.executeInline) {
                action.run();
            }
        }
    }

    private static FakeDispatcher install(final boolean executeInline) {
        PREVIOUS.set(RegionTickTasks.dispatcher());
        final FakeDispatcher fake = new FakeDispatcher(executeInline);
        RegionTickTasks.setDispatcher(fake);
        return fake;
    }

    private static Chunk loadedChunk(final World world, final boolean forceLoaded, final boolean loaded) {
        final Chunk chunk = mock(Chunk.class);
        when(chunk.isForceLoaded()).thenReturn(forceLoaded);
        when(chunk.isLoaded()).thenReturn(loaded);
        when(chunk.getX()).thenReturn(3);
        when(chunk.getZ()).thenReturn(-7);
        when(chunk.getWorld()).thenReturn(world);
        return chunk;
    }

    private static CraftWorld craftWorld() {
        // CraftWorld#getHandle 是 final 方法，无法/无需打桩：派发器已被替换为假实现，
        // 该返回值不会被使用（mock 未初始化字段，getHandle 返回 null 亦无副作用）。
        return mock(CraftWorld.class);
    }

    private static LifecyclePhase phase() {
        return new LifecyclePhase(new AtomicLong());
    }

    /**
     * 核心回归用例：不在属主线程时必须先把卸载动作转发给属主 region tick 队列，
     * 不能自己直接卸载（这正是线上刷屏的错误路径）。
     */
    @Test
    void forwardsUnloadToOwnerRegionInsteadOfUnloadingDirectly() {
        final FakeDispatcher dispatcher = install(false);
        final CraftWorld world = craftWorld();
        final Chunk chunk = loadedChunk(world, false, true);

        invoke(phase(), chunk);

        verify(chunk, never()).unload(org.mockito.ArgumentMatchers.anyBoolean());
        if (dispatcher.dispatches != 1 || dispatcher.captured == null) {
            fail("卸载动作未被转发到属主 region 队列: dispatches=" + dispatcher.dispatches);
        }
    }

    /**
     * 正向链路：被转发的任务体执行时（属主 region tick 线程）才发生真正的卸载。
     */
    @Test
    void executesActualUnloadInsideForwardedTask() {
        final FakeDispatcher dispatcher = install(true);
        final CraftWorld world = craftWorld();
        final Chunk chunk = loadedChunk(world, false, true);

        invoke(phase(), chunk);

        if (dispatcher.dispatches != 1) {
            fail("期望恰好一次转发，实际=" + dispatcher.dispatches);
        }
        verify(chunk).unload(true);
    }

    @Test
    void skipsForceLoadedChunk() {
        final FakeDispatcher dispatcher = install(true);
        final CraftWorld world = craftWorld();
        final Chunk chunk = loadedChunk(world, true, true);

        invoke(phase(), chunk);

        if (dispatcher.dispatches != 0) {
            fail("force-loaded 区块不应产生投递: dispatches=" + dispatcher.dispatches);
        }
        verify(chunk, never()).unload(org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void skipsUnloadedChunk() {
        final FakeDispatcher dispatcher = install(true);
        final CraftWorld world = craftWorld();
        final Chunk chunk = loadedChunk(world, false, false);

        invoke(phase(), chunk);

        if (dispatcher.dispatches != 0) {
            fail("未加载区块不应产生投递: dispatches=" + dispatcher.dispatches);
        }
        verify(chunk, never()).unload(org.mockito.ArgumentMatchers.anyBoolean());
    }
}
