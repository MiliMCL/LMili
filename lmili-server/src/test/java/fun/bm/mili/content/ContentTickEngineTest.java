package fun.bm.mili.content;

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
    }

    @AfterEach
    void tearDown() {
        LMili.clearCurrentOwner();
        this.engine.onPluginUnloaded(OWNER);
        this.registry.onPluginUnloaded(OWNER);
        PluginRuntimeContext.unregisterForPluginId(OWNER);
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

    private ContentDescriptor descriptor() {
        return new ContentDescriptor(ContentKind.ITEM, CONTENT_ID, "Bellflower");
    }

    private void registerActiveContext() {
        final PluginIdentity identity = PluginIdentity.of(
                OWNER, OWNER.value(), "1.0.0", OWNER.publisher(), PluginType.PLUGIN,
                Optional.empty(), "lmili.json", null);
        this.manager.register(identity);
        this.manager.setStatus(OWNER, PluginStatus.ACTIVE);
        final PluginIdentity effective = this.manager.find(OWNER).orElseThrow();
        PluginRuntimeContext.registerForPluginId(OWNER, PluginRuntimeContext.forIdentity(effective));
    }
}
