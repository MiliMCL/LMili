package fun.bm.mili.lmili.thread.scheduler.security;

import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.PluginType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SchedulerGuard} 防污染回归测试。
 *
 * <p>守护的不变量：</p>
 * <ul>
 *   <li>身份未注册时有限额放行（不阻塞、不无限制）；</li>
 *   <li>{@code lmili.system} 不再是法外之地，有独立在途上限；</li>
 *   <li>兼容桥来源的未知属主单独归类（anonymous），不占用 system 份额；</li>
 *   <li>{@code SchedulerDomain.maxConcurrentTasks} 真正参与并发闸门；</li>
 *   <li>名额释放后计数回落，可复用。</li>
 * </ul>
 */
class SchedulerGuardTest {

    private DefaultPluginIdentityManager mgr;
    private final SchedulerGuard guard = SchedulerGuard.getInstance();

    @BeforeEach
    void setUp() {
        SchedulerGuard.resetForTests();
        mgr = new DefaultPluginIdentityManager();
        LMili.setPluginIdentityManager(mgr);
    }

    @AfterEach
    void tearDown() {
        LMili.resetForTests();
        SchedulerGuard.resetForTests();
    }

    @Test
    void systemOwnerIsCountedAndReleased() {
        final SchedulerGuard.Admission a = guard.admit(LMili.SYSTEM_OWNER_ID,
                SchedulerGuard.Source.INTERNAL);
        assertTrue(a.allowed());
        assertEquals(SchedulerGuard.Reservation.SYSTEM, a.reservation());
        assertEquals(1, guard.snapshot().systemInUse());

        guard.release(a.reservation());
        assertEquals(0, guard.snapshot().systemInUse());
    }

    @Test
    void bukkitBridgeUnknownOwnerUsesAnonymousReservationNotSystem() {
        final SchedulerGuard.Admission a = guard.admit(LMili.SYSTEM_OWNER_ID,
                SchedulerGuard.Source.BUKKIT_BRIDGE);
        assertTrue(a.allowed());
        assertEquals(SchedulerGuard.Reservation.ANONYMOUS, a.reservation());
        assertEquals(1, guard.snapshot().anonymousInUse());
        assertEquals(0, guard.snapshot().systemInUse(),
                "兼容桥的未知属主不得占用 system 份额");

        guard.release(a.reservation());
        assertEquals(0, guard.snapshot().anonymousInUse());
    }

    @Test
    void unregisteredOwnerIsProvisionallyAdmittedUpToLimit() {
        final PluginId owner = PluginId.parse("xucy.provisional");
        for (int i = 0; i < 8; i++) {
            final SchedulerGuard.Admission a = guard.admit(owner, SchedulerGuard.Source.PUBLIC_API);
            assertTrue(a.allowed(), "第 " + (i + 1) + " 次提交应放行");
            assertEquals(SchedulerGuard.Reservation.PROVISIONAL, a.reservation());
        }
        assertEquals(8, guard.snapshot().provisionalInUse());

        guard.releaseProvisional(owner);
        assertEquals(7, guard.snapshot().provisionalInUse());
        assertTrue(guard.admit(owner, SchedulerGuard.Source.PUBLIC_API).allowed());
        assertEquals(8, guard.snapshot().provisionalInUse());
    }

    @Test
    void unregisteredOwnerIsRejectedBeyondLimit() {
        final PluginId owner = PluginId.parse("xucy.flood");
        for (int i = 0; i < SchedulerGuard.DEFAULT_PROVISIONAL_LIMIT_PER_OWNER; i++) {
            assertTrue(guard.admit(owner, SchedulerGuard.Source.PUBLIC_API).allowed());
        }
        final SchedulerGuard.Admission denied =
                guard.admit(owner, SchedulerGuard.Source.PUBLIC_API);
        assertFalse(denied.allowed(), "超过 provisional 上限必须拒绝");
        assertNotEquals("", denied.reason());
        assertEquals(1, guard.snapshot().deniedProvisionalLimit());
        assertEquals(SchedulerGuard.DEFAULT_PROVISIONAL_LIMIT_PER_OWNER,
                guard.snapshot().provisionalInUse(), "拒绝不得虚增在途计数");
    }

    @Test
    void registeredActiveOwnerIsAdmitted() {
        registerWithStatus(PluginId.parse("xucy.active"), PluginStatus.ACTIVE);
        final PluginId id = PluginId.parse("xucy.active");
        final SchedulerGuard.Admission a = guard.admit(id, SchedulerGuard.Source.PUBLIC_API);
        assertTrue(a.allowed());
        assertEquals(SchedulerGuard.Reservation.NONE, a.reservation());
        assertEquals(0, guard.snapshot().provisionalInUse());
    }

    @Test
    void disabledRegisteredOwnerIsRejected() {
        final PluginId id = PluginId.parse("xucy.disabled");
        registerWithStatus(id, PluginStatus.DISABLED);
        final SchedulerGuard.Admission a = guard.admit(id, SchedulerGuard.Source.PUBLIC_API);
        assertFalse(a.allowed());
        assertEquals(1, guard.snapshot().deniedStatus());
    }

    @Test
    void observeDomainEnforcesConcurrencyGate() {
        final PluginId id = PluginId.parse("xucy.observe");
        final PluginRuntimeContext ctx = registerWithStatus(id, PluginStatus.OBSERVE);

        // OBSERVE 域 maxConcurrentTasks=4；填充在途计数模拟已提交任务
        for (int i = 0; i < 4; i++) {
            ctx.resourceQuota().onTaskSubmit();
        }
        final SchedulerGuard.Admission a = guard.admit(id, SchedulerGuard.Source.PUBLIC_API);
        assertFalse(a.allowed(), "OBSERVE 插件超出域并发上限必须拒绝");
        assertEquals(1, guard.snapshot().deniedDomain());
    }

    @Test
    void conflictStatusIsRejectedBeforeDomainGate() {
        final PluginId id = PluginId.parse("xucy.conflict");
        registerWithStatus(id, PluginStatus.CONFLICT);
        final SchedulerGuard.Admission a = guard.admit(id, SchedulerGuard.Source.PUBLIC_API);
        assertFalse(a.allowed(), "CONFLICT 状态不得提交调度任务");
        assertEquals(1, guard.snapshot().deniedStatus());
    }

    @Test
    void releaseIsIdempotentAndNeverNegative() {
        guard.release(SchedulerGuard.Reservation.SYSTEM);
        guard.release(SchedulerGuard.Reservation.SYSTEM);
        guard.release(SchedulerGuard.Reservation.ANONYMOUS);
        assertEquals(0, guard.snapshot().systemInUse());
        assertEquals(0, guard.snapshot().anonymousInUse());
    }

    @Test
    void intPropertyReadsSystemPropertiesWithFallback() {
        final String key = "lmili.guard.test.intProperty";
        System.clearProperty(key);
        assertEquals(7, SchedulerGuard.intProperty(key, 7), "未设置应返回默认值");

        System.setProperty(key, "42");
        try {
            assertEquals(42, SchedulerGuard.intProperty(key, 7));
        } finally {
            System.clearProperty(key);
        }

        System.setProperty(key, "  ");
        try {
            assertEquals(7, SchedulerGuard.intProperty(key, 7), "空白应回退默认值");
        } finally {
            System.clearProperty(key);
        }

        System.setProperty(key, "not-a-number");
        try {
            assertEquals(7, SchedulerGuard.intProperty(key, 7), "非法值应回退默认值");
        } finally {
            System.clearProperty(key);
        }
    }

    // ---- helpers ----------------------------------------------------------

    /** 注册身份并按 status 构建 runtime context，返回该 context。 */
    private PluginRuntimeContext registerWithStatus(final PluginId id, final PluginStatus status) {
        final PluginIdentity identity = PluginIdentity.of(
                id, id.value(), "1.0.0", id.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        mgr.register(identity);
        mgr.setStatus(id, status);
        // 必须用 setStatus 之后的有效身份构建上下文，否则会拿到初始（DISCOVERED）派生的域/配额
        final PluginIdentity effective = mgr.find(id).orElseThrow();
        final PluginRuntimeContext ctx = PluginRuntimeContext.forIdentity(effective);
        PluginRuntimeContext.registerForPluginId(id, ctx);
        return ctx;
    }
}
