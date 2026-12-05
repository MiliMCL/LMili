package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.coordinator.ComponentState;
import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.PluginType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第三方插件协调器组件注册的回归测试。
 *
 * <p>守护：注册有身份门槛（防未授权组件进入统一生命周期）、命名空间隔离、
 * 注册后即启动、卸载时统一停止。</p>
 */
class PluginComponentRegistrationTest {

    private DefaultPluginIdentityManager mgr;
    private MiliCoordinator coordinator;

    @BeforeEach
    void setUp() {
        this.mgr = new DefaultPluginIdentityManager();
        LMili.setPluginIdentityManager(this.mgr);
        this.coordinator = new MiliCoordinator();
        LMili.installCoordinator(this.coordinator);
    }

    @AfterEach
    void tearDown() {
        try { this.coordinator.stop(); } catch (Throwable ignored) { }
        LMili.resetForTests();
    }

    @Test
    void registrationRequiresSchedulableIdentity() {
        final PluginId unregistered = PluginId.parse("xucy.unregistered");
        assertThrows(SecurityException.class,
                () -> this.coordinator.registerPluginComponent(unregistered, new TestComponent("c")));

        final PluginId disabled = registerWithStatus("xucy.disabled", PluginStatus.DISABLED);
        assertThrows(SecurityException.class,
                () -> this.coordinator.registerPluginComponent(disabled, new TestComponent("d")));
    }

    @Test
    void lateRegistrationStartsAndUnloadStops() throws Exception {
        final PluginId owner = registerWithStatus("xucy.plugin", PluginStatus.ACTIVE);
        this.coordinator.start();

        final TestComponent component = new TestComponent("demo");
        this.coordinator.registerPluginComponent(owner, component);

        final String key = "plugin.xucy.plugin.demo";
        final Optional<fun.bm.mili.lmili.api.coordinator.CoordinatorComponent> view =
                this.coordinator.component(key);
        assertTrue(view.isPresent());
        assertEquals(ComponentState.STARTED, view.get().state());
        assertTrue(component.started.get());

        assertEquals(1, this.coordinator.unregisterPluginComponents(owner));
        assertTrue(component.stopped.get());
        assertFalse(this.coordinator.component(key).isPresent());
        assertEquals(0, this.coordinator.pluginComponentCount(owner));
    }

    @Test
    void duplicateComponentIdIsRejected() {
        final PluginId owner = registerWithStatus("xucy.dup", PluginStatus.ACTIVE);
        this.coordinator.registerPluginComponent(owner, new TestComponent("same"));
        assertThrows(IllegalStateException.class,
                () -> this.coordinator.registerPluginComponent(owner, new TestComponent("same")),
                "同名组件重复注册必须拒绝，避免静默覆盖");
    }

    @Test
    void notStartedCoordinatorRegistersOnly() throws Exception {
        final PluginId owner = registerWithStatus("xucy.beforestart", PluginStatus.ACTIVE);
        final TestComponent component = new TestComponent("lazy");
        this.coordinator.registerPluginComponent(owner, component);
        // start() 之前只登记，不启动
        assertFalse(component.started.get());

        this.coordinator.start();
        assertTrue(component.started.get());
        assertEquals(ComponentState.STARTED,
                this.coordinator.component("plugin.xucy.beforestart.lazy").orElseThrow().state());
    }

    // ---- helpers ----------------------------------------------------------

    private PluginId registerWithStatus(final String value, final PluginStatus status) {
        final PluginId id = PluginId.parse(value);
        final PluginIdentity identity = PluginIdentity.of(
                id, id.value(), "1.0.0", id.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        this.mgr.register(identity);
        this.mgr.setStatus(id, status);
        return id;
    }

    private static final class TestComponent implements MiliComponent {
        private final String id;
        final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean(false);

        TestComponent(final String id) { this.id = id; }

        @Override public String id() { return id; }
        @Override public java.util.Set<String> dependencies() { return Collections.emptySet(); }
        @Override public void onStart(final CoordinatorContext ctx) { started.set(true); }
        @Override public void onStop(final CoordinatorContext ctx) { stopped.set(true); }
        @Override public String healthDetail() { return "test"; }
    }
}
