package fun.bm.mili.villager;

import fun.bm.mili.lmili.utils.thread.RegionTickTasks;
import fun.bm.mili.lmili.utils.thread.RegionTickTasks.EntityChunkRef;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Villager;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link VillagerAIController#runOnEntityThread}：触实体的操作必须派发到实体所属
 * chunk 的属主 region tick 队列，而不是在当前（全局 tick / worker）线程直接执行。
 *
 * <p>背景：moonrise 对 {@code CraftEntity#getHandle} 强制属主线程校验，线上曾因此在
 * 村民优化器的周期任务里打印 "Accessing entity state off owning region's thread"。</p>
 *
 * <p>Minecraft 实体类无法在单测 JVM 中 mock（静态初始化依赖游戏运行时），因此通过包私有的
 * {@code entityLocator} 注入定位结果，只验证派发行为本身。</p>
 */
final class VillagerAIControllerEntityThreadTest {

    private static final AtomicReference<VillagerAIController.EntityLocator> PREVIOUS_LOCATOR =
            new AtomicReference<>();
    private static final AtomicReference<RegionTickTasks.Dispatcher> PREVIOUS_DISPATCHER =
            new AtomicReference<>();

    @AfterEach
    void restore() {
        final VillagerAIController.EntityLocator prevLoc = PREVIOUS_LOCATOR.getAndSet(null);
        if (prevLoc != null) {
            VillagerAIController.entityLocator = prevLoc;
        }
        final RegionTickTasks.Dispatcher prevDisp = PREVIOUS_DISPATCHER.getAndSet(null);
        if (prevDisp != null) {
            RegionTickTasks.setDispatcher(prevDisp);
        }
    }

    private static VillagerAIController controller() {
        return new VillagerAIController(mock(Plugin.class),
                new NamespacedKey("mili", "a"), new NamespacedKey("mili", "b"),
                new NamespacedKey("mili", "c"));
    }

    /** 捕获型假派发器。executeInline=false 时只记录（模拟排队到下一 tick）。 */
    private static final class FakeDispatcher implements RegionTickTasks.Dispatcher {
        final AtomicInteger dispatches = new AtomicInteger();
        final AtomicInteger lastChunkX = new AtomicInteger(Integer.MIN_VALUE);
        final AtomicInteger lastChunkZ = new AtomicInteger(Integer.MIN_VALUE);
        volatile Runnable beforeExecute;
        boolean executeInline;

        @Override
        public void dispatch(final net.minecraft.server.level.ServerLevel level,
                             final int chunkX, final int chunkZ, final Runnable action) {
            this.dispatches.incrementAndGet();
            this.lastChunkX.set(chunkX);
            this.lastChunkZ.set(chunkZ);
            if (this.executeInline) {
                if (this.beforeExecute != null) {
                    this.beforeExecute.run();
                }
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

    /** 注入定位器：由 coordsSupplier 给出当前 chunk（模拟跨区移动）。 */
    private static Villager villagerAt(final Function<org.bukkit.entity.Entity, int[]> coordsSupplier) {
        PREVIOUS_LOCATOR.set(VillagerAIController.entityLocator);
        VillagerAIController.entityLocator =
                entity -> new EntityChunkRef(null, coordsSupplier.apply(entity)[0],
                        coordsSupplier.apply(entity)[1]);
        final Villager villager = mock(Villager.class);
        when(villager.isValid()).thenReturn(true);
        return villager;
    }

    /**
     * 核心回归用例：不在属主线程时不得直接执行实体操作，必须转发到属主 region 队列，
     * 且路由坐标取自实体当前位置。
     */
    @Test
    void doesNotRunEntityActionInlineOffOwnerThread() {
        final FakeDispatcher dispatcher = installDispatcher(false);
        final int[] coords = {3, -7};
        final Villager villager = villagerAt(e -> coords);
        final AtomicBoolean ran = new AtomicBoolean(false);

        controller().runOnEntityThread(villager, () -> ran.set(true));

        assertFalse(ran.get(), "实体操作不得在调用线程直接执行");
        assertEquals(1, dispatcher.dispatches.get(), "应转发一次到属主 region 队列");
        assertEquals(3, dispatcher.lastChunkX.get(), "路由 chunkX 应取实体所在区块");
        assertEquals(-7, dispatcher.lastChunkZ.get(), "路由 chunkZ 应取实体所在区块");
    }

    /**
     * 正向链路：转发后的任务体执行时（属主 region tick 线程）才运行真正的实体操作。
     */
    @Test
    void runsEntityActionInsideDispatchedTask() {
        final FakeDispatcher dispatcher = installDispatcher(true);
        final int[] coords = {3, -7};
        final Villager villager = villagerAt(e -> coords);
        final AtomicBoolean ran = new AtomicBoolean(false);

        controller().runOnEntityThread(villager, () -> ran.set(true));

        assertTrue(ran.get(), "派发任务体应在属主线程上执行实体操作");
        assertEquals(1, dispatcher.dispatches.get());
    }

    /**
     * 自愈路径：任务体执行时实体已跨过 region 边界 —— 应改投新位置而不是硬着头皮访问。
     */
    @Test
    void reprojectsWhenEntityMovedAcrossRegionWhileQueued() {
        final FakeDispatcher dispatcher = installDispatcher(true);
        final int[] coords = {3, -7};
        final Villager villager = villagerAt(e -> coords);
        final AtomicBoolean ran = new AtomicBoolean(false);

        // 第一次任务体执行前把实体挪到 chunk (4, -7)
        dispatcher.beforeExecute = () -> coords[0] = 4;

        controller().runOnEntityThread(villager, () -> ran.set(true));

        assertEquals(2, dispatcher.dispatches.get(), "跨区后应改投新位置一次");
        assertEquals(4, dispatcher.lastChunkX.get(), "第二次投递应使用新的 chunkX");
        assertTrue(ran.get(), "最终仍需在正确的属主线程上完成实体操作");
    }

    /**
     * 定位失败（拿不到实体句柄 / 实体已失效）时必须静默跳过本轮，不回退到当前线程。
     */
    @Test
    void skipsSilentlyWhenEntityCannotBeLocated() {
        final FakeDispatcher dispatcher = installDispatcher(true);
        PREVIOUS_LOCATOR.set(VillagerAIController.entityLocator);
        VillagerAIController.entityLocator = entity -> null;
        final Villager villager = mock(Villager.class);
        final AtomicBoolean ran = new AtomicBoolean(false);

        controller().runOnEntityThread(villager, () -> ran.set(true));

        assertEquals(0, dispatcher.dispatches.get(), "定位失败不应产生派发");
        assertFalse(ran.get(), "定位失败不得在当前线程回退执行");
    }
}
