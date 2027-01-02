package fun.bm.mili.lmili.thread.scheduler;

import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 启动期提交准入策略回归测试。
 *
 * <p>守护的不变量：异步/同步任务提交<b>绝不能排队等身份就绪</b>——适配层调用方常对
 * 提交结果 {@code future.join()}，一旦提交路径阻塞在「身份注册完成」上，就会把
 * Server 线程锁死（onEnable 阶段身份尚未注册，注册动作本身又发生在 onEnable 之后）。
 * 因此身份未注册时必须<b>立即放行</b>（不阻塞、不抛异常）；身份已注册时仍按
 * lifecycle 严格判定。</p>
 */
class PluginSchedulerBridgeAdmissionTest {

    private DefaultPluginIdentityManager mgr;

    @BeforeEach
    void setUp() {
        mgr = new DefaultPluginIdentityManager();
        LMili.setPluginIdentityManager(mgr);
    }

    @AfterEach
    void tearDown() {
        LMili.resetForTests();
    }

    @Test
    void unregisteredOwnerIsAdmittedImmediatelyWithoutQueueing() {
        // 复现 onEnable 窗口：id 已解析但身份表里还没有条目
        assertDoesNotThrow(
                () -> PluginSchedulerBridge.checkAdmission(PluginId.parse("xucy.mili")),
                "身份未注册时必须立即放行；排队或抛异常都会让 future.join() 死锁");
    }

    @Test
    void systemOwnerIsAlwaysAdmitted() {
        assertDoesNotThrow(() -> PluginSchedulerBridge.checkAdmission(LMili.SYSTEM_OWNER_ID));
    }

    @Test
    void activeRegisteredOwnerIsAdmitted() {
        mgr.register(identity("xucy.mili", "1.0.0"));
        mgr.setStatus(PluginId.parse("xucy.mili"), PluginStatus.ACTIVE);

        assertDoesNotThrow(() -> PluginSchedulerBridge.checkAdmission(PluginId.parse("xucy.mili")));
    }

    @Test
    void disabledRegisteredOwnerIsRejected() {
        mgr.register(identity("xucy.mili", "1.0.0"));
        mgr.setStatus(PluginId.parse("xucy.mili"), PluginStatus.DISABLED);

        assertThrows(SecurityException.class,
                () -> PluginSchedulerBridge.checkAdmission(PluginId.parse("xucy.mili")),
                "已注册但被禁用的插件必须被拒绝");
    }

    private static PluginIdentity identity(final String id, final String version) {
        final PluginId pid = PluginId.parse(id);
        return PluginIdentity.of(pid, pid.value(), version, pid.publisher(),
                fun.bm.mili.lmili.api.identity.PluginType.PLUGIN, Optional.empty(),
                "lmili.json", null);
    }
}
