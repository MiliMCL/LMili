package fun.bm.mili.nexus.render;

import fun.bm.mili.api.Mili;
import fun.bm.mili.api.content.ContentDescriptor;
import fun.bm.mili.api.content.ContentKind;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.content.ServerContentRegistry;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.DefaultPluginIdentityManager;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginIdentity;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.api.identity.PluginStatus;
import fun.bm.mili.lmili.api.identity.PluginType;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 渲染协作服务端行为回归测试。
 *
 * <p>守护的不变量：</p>
 * <ul>
 *   <li>默认关闭时握手后不发送任何渲染帧；</li>
 *   <li>开启且双方声明 RENDER 能力时，先全量注册表、再按上限截断的预加载请求；</li>
 *   <li>未声明 RENDER 能力的会话完全不推送；</li>
 *   <li>ACK 三态计数可观测，便于诊断客户端预加载结果。</li>
 * </ul>
 */
class RenderServiceTest {

    private static final PluginId OWNER = PluginId.parse("xucy.render");

    private boolean oldRenderEnabled;
    private int oldPreloadMaxIds;

    private ServerContentRegistry registry;
    private NexusManager manager;
    private NexusSession session;
    private RenderService service;

    @BeforeEach
    void setUp() {
        this.oldRenderEnabled = NexusConfig.renderEnabled;
        this.oldPreloadMaxIds = NexusConfig.renderPreloadMaxIds;
        NexusConfig.renderEnabled = true;
        NexusConfig.renderPreloadMaxIds = 256;

        Mili.registerContentRegistry(ServerContentRegistry.getInstance());
        this.registry = ServerContentRegistry.getInstance();
        this.registry.onPluginUnloaded(OWNER);

        final DefaultPluginIdentityManager mgr = new DefaultPluginIdentityManager();
        LMili.setPluginIdentityManager(mgr);
        LMili.clearCurrentOwner();
        final PluginId pid = OWNER;
        final PluginIdentity identity = PluginIdentity.of(pid, pid.value(), "1.0.0", pid.publisher(),
                PluginType.PLUGIN, Optional.empty(), "lmili.json", null);
        mgr.register(identity);
        mgr.setStatus(pid, PluginStatus.ACTIVE);
        PluginRuntimeContext.registerForPluginId(pid,
                PluginRuntimeContext.forIdentity(mgr.find(pid).orElseThrow()));

        LMili.bindCurrentOwner(pid);
        try {
            this.registry.register(new ContentDescriptor(ContentKind.BLOCK, "ce:bellflower", "Bellflower"));
            this.registry.register(new ContentDescriptor(ContentKind.ITEM, "ce:rice_ball", "Rice Ball"));
        } finally {
            LMili.clearCurrentOwner();
        }

        this.manager = mock(NexusManager.class);
        when(this.manager.isEnabled()).thenReturn(true);
        this.session = mock(NexusSession.class);
        when(this.session.isHandshaked()).thenReturn(true);
        when(this.session.hasCapability(CapabilitySet.RENDER)).thenReturn(true);
        when(this.session.playerName()).thenReturn("Tester");
        when(this.session.playerId()).thenReturn(UUID.randomUUID());
        when(this.session.send(any(WireType.class), any(byte[].class))).thenReturn(true);
        this.service = new RenderService(this.manager);
    }

    @AfterEach
    void tearDown() {
        LMili.clearCurrentOwner();
        this.registry.onPluginUnloaded(OWNER);
        PluginRuntimeContext.unregisterForPluginId(OWNER);
        LMili.resetForTests();
        Mili.resetContentRegistry();
        NexusConfig.renderEnabled = this.oldRenderEnabled;
        NexusConfig.renderPreloadMaxIds = this.oldPreloadMaxIds;
    }

    @Test
    void handshakePushesFullRegistryThenCappedPreload() {
        this.service.onHandshake(this.session);

        final ArgumentCaptor<WireType> types = ArgumentCaptor.forClass(WireType.class);
        final ArgumentCaptor<byte[]> payloads = ArgumentCaptor.forClass(byte[].class);
        verify(this.session, times(2)).send(types.capture(), payloads.capture());

        assertEquals(WireType.REGISTRY_DELTA, types.getAllValues().get(0));
        final RenderMessages.RegistryDelta delta =
                RenderMessages.RegistryDelta.decode(payloads.getAllValues().get(0));
        assertTrue(delta.revision() >= 1, "revision 必须从 1 起单调递增");
        assertEquals(2, delta.entries().size());
        assertEquals("ce:bellflower", delta.entries().get(0).id());
        assertEquals((byte) 0, delta.entries().get(0).kind(), "BLOCK 必须编码为 0");
        assertEquals("ce:rice_ball", delta.entries().get(1).id());
        assertEquals((byte) 1, delta.entries().get(1).kind(), "ITEM 必须编码为 1");

        assertEquals(WireType.RENDER_PRELOAD, types.getAllValues().get(1));
        final RenderMessages.RenderPreload preload =
                RenderMessages.RenderPreload.decode(payloads.getAllValues().get(1));
        assertEquals(delta.revision(), preload.revision(), "预加载必须与注册表同版本");
        assertEquals(List.of("ce:bellflower", "ce:rice_ball"), preload.contentIds());
    }

    @Test
    void preloadRequestRespectsConfiguredMaxIds() {
        NexusConfig.renderPreloadMaxIds = 1;
        this.service.pushRegistry(this.session);

        final ArgumentCaptor<WireType> types = ArgumentCaptor.forClass(WireType.class);
        final ArgumentCaptor<byte[]> payloads = ArgumentCaptor.forClass(byte[].class);
        verify(this.session, times(2)).send(types.capture(), payloads.capture());
        assertEquals(WireType.RENDER_PRELOAD, types.getAllValues().get(1));
        final RenderMessages.RenderPreload preload =
                RenderMessages.RenderPreload.decode(payloads.getAllValues().get(1));
        assertEquals(1, preload.contentIds().size(), "预加载 id 数必须受 render_preload_max_ids 约束");
    }

    @Test
    void doesNothingWhenDisabledByDefault() {
        NexusConfig.renderEnabled = false;
        this.service.onHandshake(this.session);
        verify(this.session, times(0)).send(any(WireType.class), any(byte[].class));
    }

    @Test
    void doesNothingWithoutRenderCapability() {
        when(this.session.hasCapability(CapabilitySet.RENDER)).thenReturn(false);
        this.service.onHandshake(this.session);
        // 握手/能力查询本身会读取会话状态，但绝不能产生任何下行帧。
        verify(this.session, times(0)).send(any(WireType.class), any(byte[].class));
    }

    @Test
    void countsAckOutcomesForDiagnostics() {
        this.service.handleAck(this.session, RenderMessages.RenderAck.ok(3).encode());
        this.service.handleAck(this.session, RenderMessages.RenderAck.failed(3, "missing").encode());
        this.service.handleAck(this.session,
                new RenderMessages.RenderAck(RenderMessages.Status.UNSUPPORTED, 3, "").encode());

        final String diagnostics = this.service.diagnostics();
        assertTrue(diagnostics.contains("ackOk=1"), diagnostics);
        assertTrue(diagnostics.contains("ackFailed=1"), diagnostics);
        assertTrue(diagnostics.contains("ackUnsupported=1"), diagnostics);
    }

    @Test
    void ackWithoutCapabilityIsForbidden() {
        when(this.session.hasCapability(CapabilitySet.RENDER)).thenReturn(false);

        this.service.handleAck(this.session, RenderMessages.RenderAck.ok(1).encode());

        verify(this.session).sendError(eq(HandshakeMessages.ErrorCode.FORBIDDEN), anyString());
        verify(this.session, times(0)).send(any(WireType.class), any(byte[].class));
    }

    @Test
    void malformedAckPayloadIsRejected() {
        this.service.handleAck(this.session, new byte[]{1, 2, 3});

        verify(this.session).sendError(eq(HandshakeMessages.ErrorCode.INVALID_REQUEST), anyString());
    }

    @Test
    void pushRegistrySkipsSessionsThatAreNotHandshaked() {
        when(this.session.isHandshaked()).thenReturn(false);
        this.service.pushRegistry(this.session);
        verify(this.session, times(0)).send(any(WireType.class), any(byte[].class));
    }
}
