package fun.bm.mili.utils.performance;

import fun.bm.mili.lmili.utils.thread.RegionTickTasks;
import fun.bm.mili.lmili.utils.thread.RegionTickTasks.EntityChunkRef;
import org.bukkit.entity.Item;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link LagRemover#dispatchRemoval}：实体删除必须派发到属主 region tick 队列，
 * 不能在调用线程（HubTaskScheduler 的虚拟线程 / 命令线程）直接执行。
 *
 * <p>背景：{@code entity.remove()} 与区块卸载同受 moonrise 属主线程校验约束，
 * 否则会打印 "Accessing entity state off owning region's thread" / ERROR 栈。</p>
 *
 * <p>Minecraft 实体类无法在单测 JVM 中构造，因此通过 {@link RegionTickTasks#setLocator}
 * 注入「实体 → chunk」的定位结果，只验证派发行为本身。</p>
 */
final class LagRemoverRemovalDispatchTest {

    private static final AtomicReference<RegionTickTasks.Dispatcher> PREVIOUS_DISPATCHER =
            new AtomicReference<>();
    private static final AtomicReference<RegionTickTasks.EntityLocator> PREVIOUS_LOCATOR =
            new AtomicReference<>();

    @AfterEach
    void restore() {
        final RegionTickTasks.Dispatcher prevDisp = PREVIOUS_DISPATCHER.getAndSet(null);
        if (prevDisp != null) {
            RegionTickTasks.setDispatcher(prevDisp);
        }
        final RegionTickTasks.EntityLocator prevLoc = PREVIOUS_LOCATOR.getAndSet(null);
        if (prevLoc != null) {
            RegionTickTasks.setLocator(prevLoc);
        }
    }

    /** 捕获型假派发器。executeInline=false 时只记录（模拟排队到下一 tick）。 */
    private static final class FakeDispatcher implements RegionTickTasks.Dispatcher {
        final AtomicInteger dispatches = new AtomicInteger();
        final AtomicInteger lastChunkX = new AtomicInteger(Integer.MIN_VALUE);
        final AtomicInteger lastChunkZ = new AtomicInteger(Integer.MIN_VALUE);
        boolean executeInline;

        @Override
        public void dispatch(final net.minecraft.server.level.ServerLevel level,
                             final int chunkX, final int chunkZ, final Runnable action) {
            this.dispatches.incrementAndGet();
            this.lastChunkX.set(chunkX);
            this.lastChunkZ.set(chunkZ);
            if (this.executeInline) {
                action.run();
            }
        }
    }

    private static FakeDispatcher installDispatcher(final boolean executeInline) {
        PREVIOUS_DISPATCHER.set(RegionTickTasks.dispatcher());
        final FakeDispatcher fake = new FakeDispatcher();
        fake.executeInline = executeInline;
        RegionTickTasks.setDispatcher(fake);
        return fake;
    }

    private static Item itemAt(final int chunkX, final int chunkZ) {
        PREVIOUS_LOCATOR.set(RegionTickTasks.locator());
        RegionTickTasks.setLocator(entity -> new EntityChunkRef(null, chunkX, chunkZ));
        final Item item = mock(Item.class);
        when(item.isValid()).thenReturn(true);
        return item;
    }

    /**
     * 核心回归用例：调用线程不得直接删除实体；删除动作应逐实体转发到其所属 chunk 的
     * 属主 region 队列，且路由坐标取自实体当前位置。
     */
    @Test
    void removalIsNotExecutedOnCallingThread() {
        final FakeDispatcher dispatcher = installDispatcher(false);
        final Item item = itemAt(5, -2);

        final int dispatched = LagRemover.dispatchRemoval(List.of(item));

        assertEquals(1, dispatched, "应交付一次删除");
        verify(item, never()).remove();
        assertEquals(1, dispatcher.dispatches.get(), "应转发一次到属主 region 队列");
        assertEquals(5, dispatcher.lastChunkX.get(), "路由 chunkX 应取实体所在区块");
        assertEquals(-2, dispatcher.lastChunkZ.get(), "路由 chunkZ 应取实体所在区块");
    }

    /** 正向链路：任务体执行时（属主 region tick 线程）才真正删除实体。 */
    @Test
    void removalExecutesInsideDispatchedTask() {
        installDispatcher(true);
        final Item item = itemAt(5, -2);

        LagRemover.dispatchRemoval(List.of(item));

        verify(item).remove();
    }

    /** 派发等待期间实体已失效时不得删除（任务体内的 isValid 复核）。 */
    @Test
    void invalidEntityIsNotRemoved() {
        installDispatcher(true);
        final Item item = itemAt(5, -2);
        when(item.isValid()).thenReturn(false);

        LagRemover.dispatchRemoval(List.of(item));

        verify(item, never()).remove();
    }

    /** 定位不到归属（拿不到 raw 句柄等）时静默跳过本轮，不回退到当前线程删除。 */
    @Test
    void skipsSilentlyWhenEntityCannotBeLocated() {
        final FakeDispatcher dispatcher = installDispatcher(true);
        PREVIOUS_LOCATOR.set(RegionTickTasks.locator());
        RegionTickTasks.setLocator(entity -> null);
        final Item item = mock(Item.class);

        final int dispatched = LagRemover.dispatchRemoval(List.of(item));

        assertEquals(0, dispatched);
        assertEquals(0, dispatcher.dispatches.get(), "定位失败不应产生派发");
        verify(item, never()).remove();
    }
}
