package fun.bm.mili.identity.scope;

import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PluginScopeRegistry} 运行期执法回归测试。
 *
 * <p>守护的不变量：</p>
 * <ul>
 *   <li>声明了具体 mainClass 范围的插件，闭包之外的类发起提交会被拒绝并记账；</li>
 *   <li>插件类以 lmili.system 名义提交（伪装属主）会被识别；</li>
 *   <li>全量语义、未登记属主、无法确定调用者时按既有策略放行；</li>
 *   <li>执法开关与注销清理可靠，不残留类名索引。</li>
 * </ul>
 */
class PluginScopeRegistryTest {

    private static final PluginId OWNER = PluginId.parse("xucy.scope");
    private static final String CALLER_CLASS = PluginScopeRegistryTest.class.getName();

    private final PluginScopeRegistry registry = PluginScopeRegistry.getInstance();

    @BeforeEach
    void setUp() {
        this.registry.resetForTests();
        PluginScopeRegistry.setEnforceEnabled(true);
        PluginScopeRegistry.setDegradeThreshold(8L);
        LMili.clearCurrentOwner();
        LMili.resetForTests();
    }

    @AfterEach
    void tearDown() {
        LMili.clearCurrentOwner();
        this.registry.resetForTests();
        PluginScopeRegistry.setEnforceEnabled(true);
        PluginScopeRegistry.setDegradeThreshold(8L);
        LMili.resetForTests();
    }

    @Test
    void registersClassNameIndexAndUnregistersCleanly() {
        assertNull(this.registry.ownerOfClass(CALLER_CLASS));
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));
        assertEquals(OWNER, this.registry.ownerOfClass(CALLER_CLASS));
        assertEquals(Optional.of(OWNER), this.registry.resolveCallerPlugin());

        this.registry.unregister(OWNER);
        assertNull(this.registry.ownerOfClass(CALLER_CLASS));
        assertEquals(Optional.empty(), this.registry.resolveCallerPlugin());
    }

    @Test
    void deniesSubmissionFromClassOutsideDeclaredScope() {
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS, "com.example.Allowed"),
                Set.of("com.example.Allowed")));

        final PluginScopeRegistry.Decision decision = this.registry.evaluate(OWNER);
        assertFalse(decision.allowed(), "闭包之外的类不得提交调度任务");
        assertEquals(PluginScopeRegistry.Verdict.OUT_OF_SCOPE, decision.verdict());
        assertEquals(OWNER, decision.caller());
        assertEquals(CALLER_CLASS, decision.callerClass());
        assertEquals(1L, this.registry.violations(OWNER));
        assertEquals(1L, this.registry.snapshot().outOfScopeSubmissions());
    }

    @Test
    void allowsClassInsideDeclaredScope() {
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of(CALLER_CLASS)));

        final PluginScopeRegistry.Decision decision = this.registry.evaluate(OWNER);
        assertTrue(decision.allowed());
        assertEquals(0L, this.registry.violations(OWNER));
    }

    @Test
    void detectsMaskedSubmissionAttributedToSystem() {
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));

        final PluginScopeRegistry.Decision decision = this.registry.evaluate(null);
        assertFalse(decision.allowed(), "插件类以 system 名义提交必须被识别");
        assertEquals(PluginScopeRegistry.Verdict.MASKED_SUBMISSION, decision.verdict());
        assertEquals(OWNER, decision.caller());
        assertEquals(1L, this.registry.snapshot().maskedSubmissions());
    }

    @Test
    void allowsCheckAllAndUnregisteredOwnersWithoutStackScan() {
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                true, Set.of(CALLER_CLASS), null));

        assertTrue(this.registry.evaluate(OWNER).allowed(),
                "mainClass=all 的插件不做栈扫描限制");
        assertTrue(this.registry.viewOf(OWNER).unrestricted());

        final PluginId unknown = PluginId.parse("xucy.unregistered");
        assertTrue(this.registry.evaluate(unknown).allowed(),
                "未登记属主无从判定范围，按既有 fail-open 放行");
    }

    @Test
    void enforcementSwitchDisablesDenial() {
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));
        PluginScopeRegistry.setEnforceEnabled(false);
        try {
            assertTrue(this.registry.evaluate(OWNER).allowed(),
                    "关闭执法后只保留归属索引，不再拒绝");
            assertEquals(0L, this.registry.violations(OWNER));
        } finally {
            PluginScopeRegistry.setEnforceEnabled(true);
        }
    }

    @Test
    void snapshotCountsViolationsAcrossPlugins() {
        final PluginId other = PluginId.parse("xucy.scope.other");
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));
        this.registry.register(plugin(), other, new DeclaredScopeResolver.Scope(
                false, Set.of("com.example.Other"), Set.of("com.example.Allowed")));

        assertFalse(this.registry.evaluate(OWNER).allowed());
        assertEquals(2L, this.registry.snapshot().checkedPlugins());
        assertEquals(1L, this.registry.snapshot().violationsByPlugin());
        assertNotNull(this.registry.viewOf(other));
        assertInstanceOf(Set.class, this.registry.viewOf(other).allowedClasses());
    }

    @Test
    void degradesToObserveExactlyOnceWhenThresholdReached() {
        PluginScopeRegistry.setDegradeThreshold(2L);
        final PluginIdentityManager mgr = mock(PluginIdentityManager.class);
        final PluginIdentity active = mock(PluginIdentity.class);
        when(active.status()).thenReturn(PluginStatus.ACTIVE);
        when(mgr.find(OWNER)).thenReturn(Optional.of(active));
        when(mgr.setStatus(OWNER, PluginStatus.OBSERVE)).thenReturn(Optional.of(active));
        LMili.setPluginIdentityManager(mgr);
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));

        assertFalse(this.registry.evaluate(OWNER).allowed());
        verify(mgr, never()).setStatus(any(), any());
        assertFalse(this.registry.evaluate(OWNER).allowed());
        verify(mgr, times(1)).setStatus(OWNER, PluginStatus.OBSERVE);

        // 后续违规继续记账，但不得重复降级/广播
        assertFalse(this.registry.evaluate(OWNER).allowed());
        assertEquals(3L, this.registry.violations(OWNER));
        verify(mgr, times(1)).setStatus(OWNER, PluginStatus.OBSERVE);
    }

    @Test
    void thresholdZeroDisablesDegradation() {
        PluginScopeRegistry.setDegradeThreshold(0L);
        final PluginIdentityManager mgr = mock(PluginIdentityManager.class);
        final PluginIdentity active = mock(PluginIdentity.class);
        when(active.status()).thenReturn(PluginStatus.ACTIVE);
        when(mgr.find(OWNER)).thenReturn(Optional.of(active));
        LMili.setPluginIdentityManager(mgr);
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));

        for (int i = 0; i < 5; i++) {
            assertFalse(this.registry.evaluate(OWNER).allowed());
        }
        verify(mgr, never()).setStatus(any(), any());
    }

    @Test
    void unregisterClearsDegradedMarkSoReloadCanDegradeAgain() {
        PluginScopeRegistry.setDegradeThreshold(1L);
        final PluginIdentityManager mgr = mock(PluginIdentityManager.class);
        final PluginIdentity active = mock(PluginIdentity.class);
        when(active.status()).thenReturn(PluginStatus.ACTIVE);
        when(mgr.find(OWNER)).thenReturn(Optional.of(active));
        when(mgr.setStatus(OWNER, PluginStatus.OBSERVE)).thenReturn(Optional.of(active));
        LMili.setPluginIdentityManager(mgr);
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));

        assertFalse(this.registry.evaluate(OWNER).allowed());
        verify(mgr, times(1)).setStatus(OWNER, PluginStatus.OBSERVE);

        // reload：卸载再重新登记后，降级标记必须重置，否则插件再也无法被降级
        this.registry.unregister(OWNER);
        this.registry.register(plugin(), OWNER, new DeclaredScopeResolver.Scope(
                false, Set.of(CALLER_CLASS), Set.of("com.example.Allowed")));
        assertFalse(this.registry.evaluate(OWNER).allowed());
        verify(mgr, times(2)).setStatus(OWNER, PluginStatus.OBSERVE);
    }

    /** register 只需要一个非空 Plugin 实例（实现未读取它），用动态代理避免重量构造。 */
    private static org.bukkit.plugin.Plugin plugin() {
        return (org.bukkit.plugin.Plugin) Proxy.newProxyInstance(
                PluginScopeRegistryTest.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (proxy, method, args) -> {
                    final Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return Boolean.FALSE;
                    if (rt == int.class) return 0;
                    if (rt == long.class) return 0L;
                    return null;
                });
    }
}
