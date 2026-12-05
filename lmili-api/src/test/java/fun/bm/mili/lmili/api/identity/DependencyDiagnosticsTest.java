package fun.bm.mili.lmili.api.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DependencyDiagnostics} 的回归测试：让 {@code lmili.json} 的 dependencies
 * 从「解析后无人消费」变为可观测、可注销。</p>
 */
class DependencyDiagnosticsTest {

    private final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();

    @AfterEach
    void tearDown() {
        DependencyDiagnostics.resetForTests();
    }

    private PluginId register(final String value) {
        final PluginId id = PluginId.parse(value);
        this.mgr.register(PluginIdentity.of(
                id, id.value(), "1.0.0", id.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null));
        return id;
    }

    @Test
    void declaredListIsRetained() {
        final PluginId owner = PluginId.parse("xucy.owner");
        DependencyDiagnostics.declare(owner, List.of("xucy.dep"));
        assertEquals(List.of("xucy.dep"), DependencyDiagnostics.declared(owner));
    }

    @Test
    void unresolvedReportsMissingAndMalformed() {
        final PluginId owner = register("xucy.owner");
        final PluginId present = register("xucy.dep");
        DependencyDiagnostics.declare(owner, List.of("xucy.dep", "xucy.absent", "not-a-valid-id"));

        final List<String> missing = DependencyDiagnostics.unresolvedOf(owner, this.mgr);
        assertEquals(List.of("xucy.absent", "not-a-valid-id"), missing);
        assertTrue(this.mgr.contains(present), "前置条件：dep 已注册");
    }

    @Test
    void allResolvedYieldsEmptyList() {
        final PluginId owner = register("xucy.owner2");
        final PluginId dep = register("xucy.dep2");
        DependencyDiagnostics.declare(owner, List.of(dep.value()));
        assertTrue(DependencyDiagnostics.unresolvedOf(owner, this.mgr).isEmpty());
    }

    @Test
    void unregisterClearsDeclaration() {
        final PluginId owner = register("xucy.owner3");
        DependencyDiagnostics.declare(owner, List.of("xucy.absent3"));
        assertEquals(1, DependencyDiagnostics.unresolvedOf(owner, this.mgr).size());

        DependencyDiagnostics.unregister(owner);
        assertTrue(DependencyDiagnostics.declared(owner).isEmpty());
        assertTrue(DependencyDiagnostics.unresolvedOf(owner, this.mgr).isEmpty());
    }

    @Test
    void emptyOrNullDeclarationsAreSafe() {
        final PluginId owner = register("xucy.owner4");
        DependencyDiagnostics.declare(owner, null);
        assertTrue(DependencyDiagnostics.unresolvedOf(owner, this.mgr).isEmpty());
        DependencyDiagnostics.declare(owner, List.of());
        assertTrue(DependencyDiagnostics.unresolvedOf(owner, this.mgr).isEmpty());
    }
}
