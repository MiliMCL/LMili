package fun.bm.mili.identity;

import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.LmiliJsonLoader;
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

    /**
     * 生产路径回归：身份必须经 lmili.json 解析 + bootstrap 的 Loaded→identity
     * 转换产生。改造前转换走不带声明字段的旧重载，conflicts/provides 恒为空，
     * 本类其余用例用完整重载手工构造身份，恰好掩盖了该缺陷。
     */
    @Test
    void productionConversionCarriesConflictsAndProvides() throws Exception {
        final PluginIdentity existing = productionIdentity("Alpha",
                "{\"id\":\"xucy.a\",\"name\":\"Alpha\",\"version\":\"1.0.0\",\"publisher\":\"xucy\","
                        + "\"provides\":[\"Economy\"]}");
        this.manager.register(existing);

        final PluginIdentity incoming = productionIdentity("Beta",
                "{\"id\":\"xucy.b\",\"name\":\"Beta\",\"version\":\"1.0.0\",\"publisher\":\"xucy\","
                        + "\"mainClass\":\"com.example.Beta\",\"conflicts\":[\"Xucy.A\"]}");

        assertEquals(List.of("xucy.a"), incoming.conflicts(),
                "生产转换必须保留 conflicts（且大小写规范化）");
        assertEquals(List.of("Economy"), existing.provides(),
                "生产转换必须保留 provides");
        assertEquals(List.of("com.example.Beta"), incoming.mainClasses(),
                "生产转换必须保留 mainClass 声明");
        assertEquals("Alpha", invoke(incoming),
                "经生产路径产生的身份必须能被互斥检测命中");
    }

    private static PluginIdentity productionIdentity(final String bukkitName, final String json) {
        return PluginIdentityBootstrap.identityOf(LmiliJsonLoader.parse(json), bukkitName);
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
