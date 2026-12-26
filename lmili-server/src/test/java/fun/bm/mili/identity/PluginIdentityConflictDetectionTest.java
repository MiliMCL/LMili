package fun.bm.mili.identity;

import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginType;
import fun.bm.mili.lmili.api.identity.SchedulerDelegation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 显式互斥声明检测回归测试（lmili.json 的 conflicts / provides）。
 *
 * <p>守护契约中的「保留先运行者、禁用后进入者」语义：无论互斥声明写在新插件还是
 * 既有插件一侧，检测都必须命中；能力位重复同样视为冲突。</p>
 */
class PluginIdentityConflictDetectionTest {

    private DefaultPluginIdentityManager manager;
    private PluginIdentityBootstrap bootstrap;
    private Method detect;

    @BeforeEach
    void setUp() throws Exception {
        this.manager = new DefaultPluginIdentityManager();
        this.bootstrap = new PluginIdentityBootstrap();
        this.detect = PluginIdentityBootstrap.class.getDeclaredMethod(
                "detectDeclaredConflict", PluginIdentity.class,
                fun.bm.mili.lmili.api.identity.PluginIdentityManager.class);
        this.detect.setAccessible(true);
    }

    @Test
    void incomingDeclarationDetectsExistingPlugin() throws Exception {
        final PluginIdentity existing = identity(PluginId.parse("xucy.a"), "Alpha",
                List.of(), List.of());
        this.manager.register(existing);

        final PluginIdentity incoming = identity(PluginId.parse("xucy.b"), "Beta",
                List.of("xucy.a"), List.of());

        assertEquals("Alpha", invoke(incoming));
    }

    @Test
    void symmetricDetectionWhenExistingDeclaresIncoming() throws Exception {
        final PluginIdentity existing = identity(PluginId.parse("xucy.a"), "Alpha",
                List.of("xucy.b"), List.of());
        this.manager.register(existing);

        final PluginIdentity incoming = identity(PluginId.parse("xucy.b"), "Beta",
                List.of(), List.of());

        assertEquals("Alpha", invoke(incoming),
                "既有插件声明了冲突本插件时也必须命中，否则后进入者会挤掉先运行者");
    }

    @Test
    void duplicateProvidedCapabilityIsConflict() throws Exception {
        final PluginIdentity existing = identity(PluginId.parse("xucy.a"), "Alpha",
                List.of(), List.of("Economy"));
        this.manager.register(existing);

        final PluginIdentity incoming = identity(PluginId.parse("xucy.b"), "Beta",
                List.of(), List.of("economy"));

        assertEquals("Alpha", invoke(incoming), "能力名比较必须大小写不敏感");
    }

    @Test
    void unrelatedPluginsDoNotConflict() throws Exception {
        final PluginIdentity existing = identity(PluginId.parse("xucy.a"), "Alpha",
                List.of("xucy.c"), List.of("Chat"));
        this.manager.register(existing);

        final PluginIdentity incoming = identity(PluginId.parse("xucy.b"), "Beta",
                List.of("xucy.d"), List.of("Economy"));

        assertNull(invoke(incoming));
    }

    @Test
    void declarationPointingAtUnregisteredPluginIsIgnored() throws Exception {
        final PluginIdentity incoming = identity(PluginId.parse("xucy.b"), "Beta",
                List.of("xucy.absent"), List.of());

        assertNull(invoke(incoming), "声明指向未注册插件时不得误判为冲突");
    }

    private String invoke(final PluginIdentity incoming) throws Exception {
        return (String) this.detect.invoke(this.bootstrap, incoming, this.manager);
    }

    private static PluginIdentity identity(final PluginId id, final String name,
                                           final List<String> conflicts,
                                           final List<String> provides) {
        return PluginIdentity.of(id, name, "1.0.0", id.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null, SchedulerDelegation.LMILI_REQUIRED,
                List.of(), false, conflicts, provides);
    }
}
