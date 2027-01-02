package fun.bm.mili.lmili.observability;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/**
 * {@link AutoSchedulerCapture#registerSelf(org.bukkit.plugin.Plugin)} 无宿主插件时的回归测试。
 *
 * <p>守护 Mili start - fix：核心路径下 {@code MiliOptimizations.init()} 在 POSTWORLD 阶段
 * 调用本方法时 {@code owner} 必为 null（尚无任何插件启用），此前会经
 * {@code PaperEventManager.registerEvents} 对 null 解引用抛 NPE，每次启动刷一条 WARN 堆栈。
 * 修复后应安静跳过（debug 级），不得再抛异常。</p>
 */
class AutoSchedulerCaptureNullHostTest {

    @Test
    void registerSelfWithoutHostPluginIsANoOp() {
        assertDoesNotThrow(() -> new AutoSchedulerCapture().registerSelf(null));
    }

    @Test
    void unregisterWithoutRegistrationIsSafe() {
        assertDoesNotThrow(() -> new AutoSchedulerCapture().unregister());
    }
}
