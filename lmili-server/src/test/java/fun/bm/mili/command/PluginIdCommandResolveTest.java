package fun.bm.mili.command;

import com.mojang.brigadier.context.CommandContext;
import fun.bm.mili.lmili.api.identity.PluginId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回归测试：{@code /pluginid <sub>} 省略 {@code <id>} 时不得抛 IllegalArgumentException。
 *
 * <p>背景：各子命令的字面量节点（如 {@code StatusCommand}）自身覆写了 {@code execute}，
 * 因此 {@code /pluginid status}（不带 id）会直接执行该字面量节点的 execute；而 {@code id}
 * 参数挂在下级 {@code PluginIdArgument} 节点上，此时 brigadier 上下文中并不存在 "id"。
 * 修复前 {@code PluginIdArgument.resolve} 直接调用 {@code CommandContext#getArgument}，
 * brigadier 会抛 {@code No such argument 'id' exists on this command}（即线上日志中的报错）。</p>
 */
class PluginIdCommandResolveTest {

    private static Class<?> argClass;
    private static Method resolveMethod;

    @BeforeAll
    static void setUpReflectiveHandles() throws Exception {
        argClass = Class.forName("fun.bm.mili.command.PluginIdCommand$PluginIdArgument");
        // 实例化一次以触发 CommandNode 的静态类名注册表（getNameForNode 依赖它），与生产路径一致
        Constructor<?> ctor = argClass.getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        ctor.newInstance(new Object[]{null});
        assertEquals("id", org.leavesmc.leaves.command.CommandNode.getNameForNode((Class) argClass),
                "PluginIdArgument 必须以 \"id\" 注册，否则 resolve 取不到参数");
        resolveMethod = argClass.getDeclaredMethod("resolve", org.leavesmc.leaves.command.CommandContext.class);
        resolveMethod.setAccessible(true);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static org.leavesmc.leaves.command.CommandContext leavesContext(final String presentValue) {
        final CommandContext mojang = mock(CommandContext.class);
        when(mojang.getArgument(anyString(), eq(Object.class))).thenAnswer(invocation -> {
            final String name = invocation.getArgument(0);
            if (!"id".equals(name)) {
                throw new AssertionError("unexpected argument name: " + name);
            }
            if (presentValue == null) {
                // 复刻 brigadier 对缺失参数的行为
                throw new IllegalArgumentException("No such argument '" + name + "' exists on this command");
            }
            return presentValue;
        });
        return new org.leavesmc.leaves.command.CommandContext(mojang);
    }

    @Test
    void missingIdArgumentReturnsNullInsteadOfThrowing() throws Exception {
        final var ctx = leavesContext(null);

        assertNull(resolveMethod.invoke(null, ctx),
                "<id> 缺省时必须返回 null（走 invalid_id/usage 提示分支），不得抛异常");
    }

    @Test
    void presentIdArgumentIsResolvedAsPluginId() throws Exception {
        final var ctx = leavesContext("xucy.mili");

        assertEquals(PluginId.parse("xucy.mili"), resolveMethod.invoke(null, ctx));
    }
}
