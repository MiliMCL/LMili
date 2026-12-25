package fun.bm.mili.lmili.api.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * ADDON 父域延迟绑定的回归测试（Mili start - fix）。
 *
 * <p>改造前 {@code PluginRuntimeContext} 的 Javadoc 承诺「父到达后 re-bind」，但从未实现：
 * addon 先于父启用时会固化一个「孤儿」域。现在 {@code schedulerDomain()} 每次读取都尝试
 * 从父 ctx 解析，父注册后立即生效，且无需重建 ctx（配额/统计不丢）。</p>
 */
class AddonParentDomainRebindTest {

    @AfterEach
    void tearDown() {
        PluginRuntimeContext.clearIndex();
    }

    @Test
    void addonResolvesParentDomainAfterParentRegisters() {
        final PluginId childId = PluginId.parse("xucy.parent.addon");
        final PluginId parentId = PluginId.parse("xucy.parent");

        final PluginIdentity childIdentity = PluginIdentity.of(
                childId, "child", "1.0.0", childId.publisher(), PluginType.ADDON,
                Optional.of(parentId), "lmili.json", null);
        final PluginRuntimeContext childCtx = PluginRuntimeContext.forIdentity(childIdentity);
        PluginRuntimeContext.registerForPluginId(childId, childCtx);

        // 父未注册：回退到构建期快照域
        final SchedulerDomain before = childCtx.schedulerDomain();
        assertNotNull(before);

        final PluginIdentity parentIdentity = PluginIdentity.of(
                parentId, "parent", "1.0.0", parentId.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        final PluginRuntimeContext parentCtx = PluginRuntimeContext.forIdentity(parentIdentity);
        PluginRuntimeContext.registerForPluginId(parentId, parentCtx);

        // 父注册后：addon 读取到的应是父的有效域
        assertNotSame(parentCtx.schedulerDomain(), before, "父到达前应为回退域");
        assertSame(parentCtx.schedulerDomain(), childCtx.schedulerDomain(),
                "父到达后 addon 应解析到父域");
    }

    @Test
    void nonAddonKeepsOwnDomain() {
        final PluginId id = PluginId.parse("xucy.solo");
        final PluginIdentity identity = PluginIdentity.of(
                id, "solo", "1.0.0", id.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        final PluginRuntimeContext ctx = PluginRuntimeContext.forIdentity(identity);
        final SchedulerDomain domain = ctx.schedulerDomain();
        assertSame(domain, ctx.schedulerDomain(), "非 addon 不应发生域解析变化");
    }
}
