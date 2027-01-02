package fun.bm.mili.content;

import fun.bm.mili.api.CancellableTask;
import fun.bm.mili.api.EntityScheduler;
import fun.bm.mili.api.EntityTaskContext;
import fun.bm.mili.api.Mili;
import fun.bm.mili.api.Scheduler;
import fun.bm.mili.api.content.ContentDescriptor;
import fun.bm.mili.api.content.ContentKind;
import fun.bm.mili.api.content.ContentOrphanedException;
import fun.bm.mili.api.content.ContentTickRegistration;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内容登记与专有时间刻的属主门禁回归测试。
 *
 * <p>守护的不变量：</p>
 * <ul>
 *   <li>归属不到已注册插件的内容登记/时间刻注册必须立即失败；</li>
 *   <li>已注册但状态不允许调度的属主同样被拒；</li>
 *   <li>tick 模板必须先在权威注册表登记同名内容，避免「有 tick 无定义」；</li>
 *   <li>插件卸载时其内容条目与 tick 模板被清理。</li>
 * </ul>
 */
class ContentTickEngineTest {

    private static final PluginId OWNER = PluginId.parse("xucy.content");
    private static final PluginId OTHER = PluginId.parse("xucy.other");
    private static final String CONTENT_ID = "xucy:bellflower";

    private final ServerContentRegistry registry = ServerContentRegistry.getInstance();
    private final ContentTickEngine engine = ContentTickEngine.getInstance();
    private DefaultPluginIdentityManager manager;

    @BeforeEach
    void setUp() {
        this.manager = new DefaultPluginIdentityManager();
        LMili.setPluginIdentityManager(this.manager);
        LMili.clearCurrentOwner();
        this.registry.onPluginUnloaded(OWNER);
        this.engine.onPluginUnloaded(OWNER);
        this.registry.onPluginUnloaded(OTHER);
        this.engine.onPluginUnloaded(OTHER);
        // 引擎排期走 Mili.scheduler()；测试环境默认是 Noop（返回 NONE 句柄，
        // 按排期失败处理），注入一个返回存活句柄的假调度器。
        Mili.registerScheduler(new FakeScheduler(false));
    }

    @AfterEach
    void tearDown() {
        LMili.clearCurrentOwner();
        this.engine.onPluginUnloaded(OWNER);
        this.registry.onPluginUnloaded(OWNER);
        this.engine.onPluginUnloaded(OTHER);
        this.registry.onPluginUnloaded(OTHER);
        PluginRuntimeContext.unregisterForPluginId(OWNER);
        PluginRuntimeContext.unregisterForPluginId(OTHER);
        Mili.resetScheduler();
        LMili.resetForTests();
    }

    @Test
    void contentRegistrationRequiresAttributableOwner() {
        final SecurityException e = assertThrows(SecurityException.class,
                () -> this.registry.register(descriptor()));
        assertTrue(e.getMessage().contains("attributed to a registered plugin identity"));
        assertNull(this.registry.findById(CONTENT_ID));
    }

    @Test
    void contentRegistrationRejectsUnregisteredOwner() {
        LMili.bindCurrentOwner(OWNER);
        assertThrows(SecurityException.class, () -> this.registry.register(descriptor()));
        assertNull(this.registry.findById(CONTENT_ID));
    }

    @Test
    void activeOwnerRegistersAndUnregistersContent() {
        registerActiveContext();
        LMili.bindCurrentOwner(OWNER);
        try {
            this.registry.register(descriptor());

            final ContentDescriptor found = this.registry.findById(CONTENT_ID);
            assertNotNull(found);
            assertEquals(ContentKind.ITEM, found.kind());
            assertTrue(this.registry.isOwnedBy(CONTENT_ID, OWNER));
            assertTrue(this.registry.entries().contains(found));

            assertTrue(this.registry.unregister(CONTENT_ID));
            assertNull(this.registry.findById(CONTENT_ID));
            assertFalse(this.registry.unregister(CONTENT_ID), "重复注销应返回 false");
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    @Test
    void unloadingPluginDropsItsContentEntries() {
        registerActiveContext();
        LMili.bindCurrentOwner(OWNER);
        try {
            this.registry.register(descriptor());
            assertEquals(1, this.registry.onPluginUnloaded(OWNER));
            assertNull(this.registry.findById(CONTENT_ID));
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    @Test
    void tickTemplateRequiresPreviouslyRegisteredContent() {
        registerActiveContext();
        LMili.bindCurrentOwner(OWNER);
        try {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> this.engine.register(new ContentTickRegistration(
                            CONTENT_ID, 1, 0, ctx -> { })));
            assertTrue(e.getMessage().contains("not registered"));
            assertEquals(0, this.engine.registrationCount());
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    @Test
    void tickTemplateRegistersTracksAndCancels() {
        registerActiveContext();
        LMili.bindCurrentOwner(OWNER);
        try {
            this.registry.register(descriptor());
            final var handle = this.engine.register(new ContentTickRegistration(
                    CONTENT_ID, 20, 0, ctx -> { }));

            assertEquals(1, this.engine.registrationCount());
            assertEquals(CONTENT_ID, handle.contentId());
            assertFalse(handle.isCancelled());
            assertEquals(1L, this.engine.snapshot().templates());

            handle.cancel();
            assertTrue(handle.isCancelled());
            assertTrue(handle.isDone());
            assertEquals(0, this.engine.registrationCount());
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    @Test
    void tickRegistrationWithoutOwnerIsRejected() {
        assertThrows(SecurityException.class, () -> this.engine.register(
                new ContentTickRegistration(CONTENT_ID, 1, 0, ctx -> { })));
        assertEquals(0, this.engine.registrationCount());
    }

    @Test
    void contentOrphanedExceptionExposesReason() {
        final ContentOrphanedException exception = new ContentOrphanedException(
                CONTENT_ID, ContentOrphanedException.Reason.CHUNK_UNLOADED);
        assertEquals(ContentOrphanedException.Reason.CHUNK_UNLOADED, exception.getReason());
        assertEquals(CONTENT_ID, exception.getContentId());
        assertTrue(exception.getMessage().contains("CHUNK_UNLOADED"));
    }

    @Test
    void nonOwnerCannotOverwriteOrUnregisterContent() {
        registerActiveContext(OWNER);
        registerActiveContext(OTHER);
        LMili.bindCurrentOwner(OWNER);
        this.registry.register(descriptor());
        LMili.bindCurrentOwner(OTHER);
        try {
            assertThrows(SecurityException.class, () -> this.registry.register(
                    new ContentDescriptor(ContentKind.BLOCK, CONTENT_ID, "Hijacked")),
                    "异属主覆盖他人内容登记必须被拒绝");
            assertEquals(ContentKind.ITEM, this.registry.findById(CONTENT_ID).kind(),
                    "被拒的覆盖不得改变原登记");
            assertThrows(SecurityException.class, () -> this.registry.unregister(CONTENT_ID),
                    "异属主注销他人内容登记必须被拒绝");
            assertNotNull(this.registry.findById(CONTENT_ID));
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    @Test
    void nonOwnerCannotTickOrTakeOverTemplate() {
        registerActiveContext(OWNER);
        registerActiveContext(OTHER);
        LMili.bindCurrentOwner(OWNER);
        this.registry.register(descriptor());
        final var handle = this.engine.register(new ContentTickRegistration(
                CONTENT_ID, 20, 0, ctx -> { }));
        LMili.bindCurrentOwner(OTHER);
        try {
            assertThrows(SecurityException.class, () -> this.engine.register(
                    new ContentTickRegistration(CONTENT_ID, 1, 0, ctx -> { })),
                    "异属主为他人内容注册/接管 tick 模板必须被拒绝");
            assertFalse(handle.isCancelled(), "原模板不得被接管尝试取消");
            assertEquals(1, this.engine.registrationCount());
        } finally {
            LMili.clearCurrentOwner();
            handle.cancel();
        }
    }

    @Test
    void scheduleFailureDisablesTemplateInsteadOfFakeDeath() {
        registerActiveContext(OWNER);
        Mili.registerScheduler(new FakeScheduler(true));
        LMili.bindCurrentOwner(OWNER);
        try {
            this.registry.register(descriptor());
            final var handle = this.engine.register(new ContentTickRegistration(
                    CONTENT_ID, 20, 0, ctx -> { }));
            assertTrue(handle.isCancelled(),
                    "连续排期失败达上限后模板必须停用，而不是留在索引里假死");
            assertEquals(0, this.engine.registrationCount());
            assertTrue(this.engine.snapshot().failed() >= ContentTickEngine.MAX_CONSECUTIVE_SCHEDULE_FAILURES,
                    "排期失败必须计入 failureCount");
        } finally {
            LMili.clearCurrentOwner();
        }
    }

    private ContentDescriptor descriptor() {
        return new ContentDescriptor(ContentKind.ITEM, CONTENT_ID, "Bellflower");
    }

    private void registerActiveContext() {
        registerActiveContext(OWNER);
    }

    private void registerActiveContext(final PluginId owner) {
        final PluginIdentity identity = PluginIdentity.of(
                owner, owner.value(), "1.0.0", owner.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        this.manager.register(identity);
        this.manager.setStatus(owner, PluginStatus.ACTIVE);
        final PluginIdentity effective = this.manager.find(owner).orElseThrow();
        PluginRuntimeContext.registerForPluginId(owner, PluginRuntimeContext.forIdentity(effective));
    }

    /** 只实现延迟排期的假调度器；reject=true 时模拟提交被拒（已取消句柄）。 */
    private record FakeScheduler(boolean reject) implements Scheduler {
        @Override
        public EntityScheduler forEntity(final org.bukkit.entity.Entity entity) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void runAt(final org.bukkit.Location location,
                          final java.util.function.Consumer<EntityTaskContext> task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void runAsync(final Runnable task) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void runDelayed(final Runnable task, final long delay,
                               final java.util.concurrent.TimeUnit unit) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CancellableTask runDelayedCancellable(final Runnable task, final long delay,
                                                     final java.util.concurrent.TimeUnit unit) {
            if (this.reject) {
                return new CancellableTask() {
                    @Override public boolean cancel() { return false; }
                    @Override public boolean isCancelled() { return true; }
                    @Override public boolean isDone() { return true; }
                };
            }
            return new CancellableTask() {
                @Override public boolean cancel() { return true; }
                @Override public boolean isCancelled() { return false; }
                @Override public boolean isDone() { return false; }
            };
        }

        @Override
        public String version() {
            return "test";
        }
    }
}
