package fun.bm.mili.lmili.api.identity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * lmili.json {@code permissions} 声明与 {@link PermissionContext} 细粒度授权的回归测试。
 *
 * <p>改造前 {@code PermissionContext.granted} 从未被填充，插件没有申请入口；
 * 现在声明可被解析并授予（由 PluginIdentityBootstrap 应用）。</p>
 */
class PermissionDeclarationTest {

    private static final String BASE =
            "\"id\":\"xucy.perm\",\"name\":\"Perm\",\"version\":\"1.0.0\",\"publisher\":\"xucy\"";

    @Test
    void parsesPermissionsList() {
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse(
                "{" + BASE + ",\"permissions\":[\"nexus.media.play\",\"chunk.preload\"]}");
        assertEquals(List.of("nexus.media.play", "chunk.preload"), loaded.permissions());
    }

    @Test
    void absentPermissionsIsEmpty() {
        final LmiliJsonLoader.Loaded loaded = LmiliJsonLoader.parse("{" + BASE + "}");
        assertTrue(loaded.permissions().isEmpty());
    }

    @Test
    void grantIsIdempotentAndTrimmed() {
        final PermissionContext ctx = new PermissionContext(PermissionLevel.SCHEDULER);
        assertFalse(ctx.hasAction("chunk.preload"));
        assertTrue(ctx.grant("  chunk.preload  "));
        assertTrue(ctx.hasAction("chunk.preload"));
        assertFalse(ctx.grant("chunk.preload"), "重复授权不得返回新增");
        assertFalse(ctx.grant(""), "空动作不得授权");
        assertFalse(ctx.grant("   "), "空白动作不得授权");
    }

    @Test
    void grantedViewIsMutableSafe() {
        final PermissionContext ctx = new PermissionContext(PermissionLevel.NONE);
        ctx.grant("a");
        assertEquals(1, ctx.granted().size());
        assertEquals(1, ctx.actions().size());
    }
}
