package fun.bm.mili.lmili.api.identity;

import fun.bm.mili.lmili.api.identity.conflict.ConflictReason;
import fun.bm.mili.lmili.api.identity.conflict.PluginIdentityConflict;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DefaultPluginIdentityManager#register} 实例冲突回归测试。
 *
 * <p>守护 S-15：同 id + 同版本可能是「同一 Bukkit 插件实例热重载」（应复用身份），
 * 也可能是「不同插件实例争用同一 id」（必须记冲突并拒绝，不能静默共享身份）。</p>
 */
class PluginIdentityInstanceConflictTest {

    private static final PluginId ID = PluginId.parse("xucy.dup");

    private static PluginIdentity identity(final String bukkitName) {
        return PluginIdentity.of(ID, "dup", "1.0.0", "xucy", PluginType.PLUGIN,
                Optional.empty(), "lmili.json", bukkitName);
    }

    @Test
    void sameInstanceReregistrationReusesIdentity() {
        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        final PluginIdentity first = mgr.register(identity("DupPlugin"));
        final PluginIdentity second = mgr.register(identity("DupPlugin"));

        assertEquals(first, second, "同一实例重复注册应返回既有身份");
        assertTrue(mgr.getConflicts(ID).isEmpty(), "同一实例重注册不应记冲突");
    }

    @Test
    void differentInstanceSameIdAndVersionRecordsConflict() {
        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        final PluginIdentity first = mgr.register(identity("PluginA"));
        final PluginIdentity second = mgr.register(identity("PluginB"));

        assertEquals(first, second, "后注册者不得覆盖既有身份");
        assertEquals(1, mgr.getConflicts(ID).size(), "不同实例争用同一 id 必须留痕");
        final PluginIdentityConflict conflict = mgr.getConflicts(ID).iterator().next();
        assertEquals(ConflictReason.INSTANCE_MISMATCH, conflict.reason());
        assertNotNull(mgr.find(ID).orElseThrow());
    }
}
