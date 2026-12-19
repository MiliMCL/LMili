package fun.bm.mili.nexus.client;

import com.mojang.logging.LogUtils;
import fun.bm.mili.nexus.chunk.ChunkMessages;
import fun.bm.mili.nexus.compute.ComputeMessages;
import fun.bm.mili.nexus.event.EventMessages;
import fun.bm.mili.nexus.media.MediaMessages;
import fun.bm.mili.nexus.media.MediaScope;
import fun.bm.mili.nexus.notify.NotifyMessages;
import fun.bm.mili.nexus.passthrough.PassthroughMessages;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.NexusFramer;
import fun.bm.mili.nexus.protocol.NexusPayload;
import fun.bm.mili.nexus.protocol.NexusProtocol;
import fun.bm.mili.nexus.resourcepack.ResourcePackMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.render.RenderMessages;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;

/**
 * LMili Nexus 客户端 Mod 入口（Fabric Loader，MC 26.2 / mojmap 官方命名空间）。
 *
 * <p>职责：把纯 Java 协议核心 {@link NexusClientProtocol} 接到原版
 * {@code custom_payload} 通道。进入服务器（play 阶段）时发送 HELLO；握手成功后
 * 提交三项只读演示请求（共享计算、区块订阅、媒体缺失资源），并处理下行结果
 * （COMPUTE_RESULT / CHUNK_STATE_UPDATE / MEDIA_PLAY / MEDIA_FEEDBACK 等）。
 * 面向玩家的聊天栏不输出任何 Nexus 提示（普通玩家无需也无法据此诊断），
 * 运行细节只记 debug 日志。音频解码播放不在本 Mod 范围，只回报缺失。
 */
public final class NexusClientMod implements ClientModInitializer {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String DEMO_COMPUTE_TASK = "nexus.compute.sha256-hex";
    private static final byte[] DEMO_COMPUTE_INPUT = "nexus-e2e".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    /** 演示用轨道标识；对应资源在本机不存在，用于走通“缺失资源”回报路径。 */
    private static final String DEMO_MEDIA_TRACK = "nexus-e2e-demo";
    private static final String DEMO_MEDIA_RESOURCE = "nexus:missing_demo";
    /** 移动时的位置上报周期（tick）；静止时放宽到 {@link #REPORT_IDLE_TICKS}。 */
    private static final int REPORT_MOVING_TICKS = 10;
    private static final int REPORT_IDLE_TICKS = 30;
    /** 判定“仍在移动”的水平位移平方阈值（约 0.25 格）。 */
    private static final double MOVE_EPSILON_SQ = 0.0625D;
    /** 心跳 PING 周期（tick），仅为活性探测，不携带数据。 */
    private static final int HEARTBEAT_INTERVAL_TICKS = 100;
    /** NOT_HANDSHAKED 后自动重发 HELLO 的最小间隔（毫秒），防止握手风暴。 */
    private static final long HELLO_RETRY_INTERVAL_MS = 3_000L;

    private final NexusClientProtocol protocol = new NexusClientProtocol();
    /** 媒体真实播放落地（原版声音引擎）。 */
    private final MediaPlayback mediaPlayback = new MediaPlayback();
    private final java.util.concurrent.atomic.AtomicInteger outgoingSequence =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 最近一次进服的发送通道，用于握手成功后发起演示请求与周期位置上报。 */
    private volatile PacketSender joinedSender;
    /** 位置上报节流计数。 */
    private int positionTickCounter;
    /** 心跳节流计数。 */
    private int heartbeatCounter;
    /** 上一次上报的水平位置，用于自适频率判定。 */
    private double lastReportX;
    private double lastReportZ;
    private boolean hasLastPosition;
    /** 自上次上报以来是否仍有明显位移。 */
    private boolean positionMoved;
    /** 待回执的预测区块坐标（收到服务端状态更新时写入）。 */
    private int pendingAckX;
    private int pendingAckZ;
    private boolean hasPendingAck;
    /** 已回执过的预测坐标，避免同一坐标重复回执。 */
    private int lastAckedX;
    private int lastAckedZ;
    /** 最近一次因 NOT_HANDSHAKED 重发 HELLO 的时间戳。 */
    private volatile long lastHelloRetryMillis;

    @Override
    public void onInitializeClient() {
        // 26.2 官方 Clientbound/ServerboundCustomPayloadPacket 只登记 BrandPayload；
        // fabric-networking-api-v1 通过 mixin 把这里注册的类型动态注入协议类型表，
        // 之后 registerGlobalReceiver 的断言才能通过（否则 entrypoint 直接崩溃）。
        PayloadTypeRegistry.clientboundPlay().register(NexusPayload.TYPE, NexusPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(NexusPayload.TYPE, NexusPayload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(NexusPayload.TYPE, this::onPayload);
        ClientPlayConnectionEvents.JOIN.register(this::onJoin);
        ClientPlayConnectionEvents.DISCONNECT.register(this::onLeave);
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        final String marker = String.format(
                "[Nexus] client mod initialized (protocol %d.%d, channel %s)",
                NexusProtocol.PROTOCOL_MAJOR, NexusProtocol.PROTOCOL_MINOR, NexusProtocol.CHANNEL_ID);
        // 同时走 log4j 与原始 stdout：部分启动器/日志配置会吞掉 Loader 的 INFO 行，
        // 原始 stdout 让「Mod 已加载」在游戏进程输出中始终可见。
        LOGGER.info(marker);
        System.out.println(marker);
        writeBootMarker();
    }

    private static void writeBootMarker() {
        try {
            final java.nio.file.Path path = java.nio.file.Path.of("logs", "nexus-client-boot.log");
            java.nio.file.Files.writeString(path, "initialized at " + java.time.Instant.now()
                    + ", protocol " + NexusProtocol.PROTOCOL_MAJOR + "." + NexusProtocol.PROTOCOL_MINOR
                    + ", channel " + NexusProtocol.CHANNEL_ID + System.lineSeparator());
        } catch (Exception error) {
            LOGGER.warn("[Nexus] failed to write boot marker", error);
        }
    }

    private void onJoin(final ClientPacketListener listener, final PacketSender sender, final Minecraft client) {
        this.joinedSender = sender;
        sendHello(sender);
        LOGGER.debug("[Nexus] joined server, HELLO sent (protocol v{})", NexusProtocol.PROTOCOL_VERSION);
    }

    /** 重置本地协议状态并封帧发送 HELLO（进服与 NOT_HANDSHAKED 自愈共用）。 */
    private void sendHello(final PacketSender sender) {
        this.protocol.clear();
        final int serviceMask = CapabilitySet.of(NexusProtocol.SERVER_CAPABILITIES).toServiceMask();
        // buildHelloPayload 返回的是逻辑负载，必须先封帧再上线路（否则服务端 framer 报 bad magic）。
        sendFramed(sender, WireType.HELLO, this.protocol.buildHelloPayload(serviceMask));
        LOGGER.debug("[Nexus] HELLO sent (serviceMask=0x{})", Integer.toHexString(serviceMask));
    }

    /** 收到 NOT_HANDSHAKED 时自动重发 HELLO 自愈（例如服务端侧会话曾被重建），限流防风暴。 */
    private void retryHandshakeAfterReset() {
        final PacketSender sender = this.joinedSender;
        if (sender == null) {
            return;
        }
        final long now = System.currentTimeMillis();
        if (now - this.lastHelloRetryMillis < HELLO_RETRY_INTERVAL_MS) {
            return;
        }
        this.lastHelloRetryMillis = now;
        sendHello(sender);
        LOGGER.info("[Nexus] handshake retried after NOT_HANDSHAKED (server session was reset)");
    }

    private void onLeave(final ClientPacketListener listener, final Minecraft client) {
        this.protocol.clear();
        this.joinedSender = null;
        this.hasPendingAck = false;
        this.hasLastPosition = false;
        this.positionMoved = false;
        this.positionTickCounter = 0;
        this.heartbeatCounter = 0;
        this.mediaPlayback.clear();
        RenderContentIndex.getInstance().clear();
        LOGGER.debug("[Nexus] left server, session state cleared");
    }

    /**
     * 客户端 tick 钩子：周期上报玩家位置，供服务端做行为预测驱动预取。
     * 未进服/无 sender 时静默跳过；发送异常不影响游戏线程。
     */
    private void onClientTick(final Minecraft client) {
        if (client.player == null) {
            return;
        }
        tickHeartbeat(client);
        tickAckReceipt(client);
        tickPositionReport(client);
    }

    /** 低频心跳：让服务端能区分“静默但在线”和“连接已死”，不携带任何数据。 */
    private void tickHeartbeat(final Minecraft client) {
        this.heartbeatCounter++;
        if (this.heartbeatCounter < HEARTBEAT_INTERVAL_TICKS) {
            return;
        }
        this.heartbeatCounter = 0;
        final PacketSender sender = this.joinedSender;
        if (sender == null) {
            return;
        }
        try {
            sendFramed(sender, WireType.PING, new byte[0]);
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] ping failed: {}", t.toString());
        }
    }

    /**
     * ACK 回执：服务端推送的预测区块坐标若在客户端本地已加载为完整区块，
     * 就回一条 CHUNK_ACK，把三态追踪的最后一环真正接通。
     */
    private void tickAckReceipt(final Minecraft client) {
        if (!this.hasPendingAck) {
            return;
        }
        if (this.pendingAckX == this.lastAckedX && this.pendingAckZ == this.lastAckedZ) {
            this.hasPendingAck = false;
            return;
        }
        if (!isChunkLoaded(client, this.pendingAckX, this.pendingAckZ)) {
            return;
        }
        final PacketSender sender = this.joinedSender;
        this.hasPendingAck = false;
        if (sender == null) {
            return;
        }
        try {
            sendFramed(sender, WireType.CHUNK_ACK,
                    new ChunkMessages.ChunkAck(this.pendingAckX, this.pendingAckZ).encode());
            this.lastAckedX = this.pendingAckX;
            this.lastAckedZ = this.pendingAckZ;
            LOGGER.debug("[Nexus] chunk ack sent: ({}, {})", this.lastAckedX, this.lastAckedZ);
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] chunk ack failed: {}", t.toString());
        }
    }

    /** 位置上报：移动时 10 tick 一帧，静止放宽到 30 tick（服务端锚点新鲜度上限 2 秒仍满足）。 */
    private void tickPositionReport(final Minecraft client) {
        this.positionTickCounter++;
        final int interval = this.positionMoved ? REPORT_MOVING_TICKS : REPORT_IDLE_TICKS;
        if (this.positionTickCounter < interval) {
            return;
        }
        this.positionTickCounter = 0;
        final PacketSender sender = this.joinedSender;
        if (sender == null) {
            return;
        }
        final double x = client.player.getX();
        final double z = client.player.getZ();
        if (this.hasLastPosition) {
            final double dx = x - this.lastReportX;
            final double dz = z - this.lastReportZ;
            this.positionMoved = dx * dx + dz * dz > MOVE_EPSILON_SQ;
        } else {
            this.positionMoved = true;
        }
        this.lastReportX = x;
        this.lastReportZ = z;
        this.hasLastPosition = true;
        try {
            final ChunkMessages.ChunkPosition position = new ChunkMessages.ChunkPosition(
                    (float) x, (float) client.player.getY(), (float) z);
            sendFramed(sender, WireType.CHUNK_POSITION, position.encode());
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] position report failed: {}", t.toString());
        }
    }

    /** 客户端本地是否已加载指定完整区块（只读查询，不触发生成）。 */
    private static boolean isChunkLoaded(final Minecraft client, final int chunkX, final int chunkZ) {
        try {
            if (client == null || client.level == null) {
                return false;
            }
            return client.level.getChunkSource()
                    .getChunk(chunkX, chunkZ, ChunkStatus.FULL, false) instanceof LevelChunk;
        } catch (final Throwable t) {
            return false;
        }
    }

    /** 封帧并逐帧发送；sequenceId 单调递增以便服务端区分请求。 */
    private void sendFramed(final PacketSender sender, final WireType type, final byte[] payload) {
        for (final byte[] frame : this.protocol.encode(type, this.outgoingSequence.getAndIncrement(), payload)) {
            sender.sendPacket(new NexusPayload(frame));
        }
    }

    /** 握手成功后发起只读演示请求（共享计算 sha256-hex + 区块订阅），验证请求→结果闭环。 */
    private void submitDemoRequests() {
        final PacketSender sender = this.joinedSender;
        if (sender == null) {
            return;
        }
        final ComputeMessages.ComputeSubmit submit = new ComputeMessages.ComputeSubmit(
                DEMO_COMPUTE_TASK, 0L, false, DEMO_COMPUTE_INPUT);
        sendFramed(sender, WireType.COMPUTE_SUBMIT, submit.encode());
        LOGGER.debug("[Nexus] demo compute submitted: task={}", DEMO_COMPUTE_TASK);

        final ChunkMessages.ChunkSubscribe subscribe =
                new ChunkMessages.ChunkSubscribe(true, 2, 1);
        sendFramed(sender, WireType.CHUNK_SUBSCRIBE, subscribe.encode());
        LOGGER.debug("[Nexus] demo chunk subscription sent: radius=2 lookahead=1");

        // 媒体演示：本机没有 nexus:missing_demo 资源，服务端会把 MEDIA_PLAY 扇回，
        // 客户端据此走缺失回报路径（MEDIA_FEEDBACK/MISSING_RESOURCE）。
        final MediaMessages.MediaPlay play = new MediaMessages.MediaPlay(
                DEMO_MEDIA_TRACK, DEMO_MEDIA_RESOURCE, MediaScope.SELF, 1.0f, false, 0, 1);
        sendFramed(sender, WireType.MEDIA_PLAY, play.encode());
        LOGGER.debug("[Nexus] demo media play sent: track={} resource={}",
                DEMO_MEDIA_TRACK, DEMO_MEDIA_RESOURCE);

        // 事件通道演示：请求回执，验证 CLIENT_EVENT → EVENT_RECEIPT 闭环。
        final byte[] eventData = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        sendFramed(sender, WireType.CLIENT_EVENT,
                new EventMessages.ClientEvent("nexus.demo.event",
                        EventMessages.FLAG_REPLY_REQUESTED, eventData).encode());
        LOGGER.debug("[Nexus] demo client event sent (reply requested)");
    }

    private void onPayload(final NexusPayload payload, final ClientPlayNetworking.Context context) {
        final NexusFramer.Decoded decoded = this.protocol.decode(payload.data());
        switch (decoded.kind()) {
            case COMPLETE -> {
                // 渲染与发声都要在主线程；Fabric 的接收回调不保证线程，这里显式切回。
                final Minecraft client = context.client();
                final WireType type = decoded.type();
                final byte[] bytes = decoded.payload();
                client.execute(() -> route(client, type, bytes));
            }
            case PENDING -> {
                // 分片等待中，无需提示
            }
            case ERROR -> LOGGER.warn("[Nexus] malformed frame from server: {}", decoded.error());
        }
    }

    private void route(final Minecraft client, final WireType type, final byte[] payload) {
        switch (type) {
            case WELCOME -> {
                final HandshakeMessages.Welcome welcome = this.protocol.parseWelcome(payload);
                if (welcome.status() == HandshakeMessages.Status.OK) {
                    LOGGER.debug("[Nexus] handshake ok: session={} caps=0x{} server={}",
                            welcome.sessionId(), Long.toHexString(welcome.capabilities()), welcome.serverVersion());
                    if ((welcome.capabilities() & CapabilitySet.RENDER) != 0L) {
                        LOGGER.debug("[Nexus] render collaboration negotiated; awaiting REGISTRY_DELTA");
                    }
                    submitDemoRequests();
                } else {
                    // 版本/能力不匹配属可支持事件，保留一条 warn；不对玩家呈现。
                    LOGGER.warn("[Nexus] handshake rejected: status={} message={}", welcome.status(), welcome.message());
                }
            }
            case ERROR -> {
                final HandshakeMessages.ErrorEnvelope error = this.protocol.parseError(payload);
                // 会话被服务端判定未握手时自动重发 HELLO，避免任何原因的会话重建演变成持续报错。
                if (error.code() == HandshakeMessages.ErrorCode.NOT_HANDSHAKED) {
                    retryHandshakeAfterReset();
                }
                // 错误只记 debug：玩家无法据此诊断，不应出现在聊天栏。
                LOGGER.debug("[Nexus] server error: code={} message={}", error.code(), error.message());
            }
            case PONG -> LOGGER.debug("[Nexus] pong");
            case COMPUTE_RESULT -> {
                final ComputeMessages.ComputeResult result = ComputeMessages.ComputeResult.decode(payload);
                final int length = result.result() == null ? 0 : result.result().length;
                LOGGER.debug("[Nexus] compute result: status={} impl={} cached={} len={} message={}",
                        result.status(), result.implVersion(), result.cached(), length, result.message());
            }
            case CHUNK_STATE_UPDATE -> {
                final ChunkMessages.ChunkStateUpdate update = ChunkMessages.ChunkStateUpdate.decode(payload);
                // 记录待回执坐标：本地加载完成后由 tickAckReceipt 回 CHUNK_ACK。
                if (update.hasPrediction()) {
                    this.pendingAckX = update.predictedChunkX();
                    this.pendingAckZ = update.predictedChunkZ();
                    this.hasPendingAck = true;
                }
                LOGGER.debug("[Nexus] chunk state update: {}", update);
            }
            case MEDIA_PLAY -> {
                final MediaMessages.MediaPlay play = MediaMessages.MediaPlay.decode(payload);
                LOGGER.debug("[Nexus] media play fanned out: track={} resource={} scope={}",
                        play.trackId(), play.resourceId(), play.scope());
                final MediaPlayback.Result result = this.mediaPlayback.play(play);
                if (result != MediaPlayback.Result.PLAYED) {
                    // 如实回报：不存在/无法解析的资源走 MISSING_RESOURCE，不伪造播放。
                    final int code = switch (result) {
                        case INVALID_ID -> MediaMessages.FeedbackCode.UNSUPPORTED_FORMAT;
                        case MISSING_RESOURCE -> MediaMessages.FeedbackCode.MISSING_RESOURCE;
                        default -> MediaMessages.FeedbackCode.PLAYBACK_ERROR;
                    };
                    final PacketSender sender = this.joinedSender;
                    if (sender != null) {
                        sendFramed(sender, WireType.MEDIA_FEEDBACK,
                                new MediaMessages.MediaFeedback(play.trackId(), code).encode());
                    }
                }
            }
            case MEDIA_STOP -> {
                final MediaMessages.MediaTrackControl control =
                        MediaMessages.MediaTrackControl.decode(payload);
                this.mediaPlayback.stop(control.trackId());
                LOGGER.debug("[Nexus] media stop fanned out: track={}", control.trackId());
            }
            case MEDIA_PAUSE, MEDIA_RESUME, MEDIA_VOLUME, MEDIA_LOOP, MEDIA_SEEK ->
                    LOGGER.debug("[Nexus] media control not supported by this client mod: {}", type);
            case MEDIA_STATE -> {
                final MediaMessages.MediaState state = MediaMessages.MediaState.decode(payload);
                LOGGER.debug("[Nexus] media state: {}", state);
            }
            case MEDIA_FEEDBACK -> {
                final MediaMessages.MediaFeedback feedback = MediaMessages.MediaFeedback.decode(payload);
                LOGGER.debug("[Nexus] media feedback: {}", feedback);
            }
            case SERVER_NOTIFY -> {
                final NotifyMessages.ServerNotify notify = NotifyMessages.ServerNotify.decode(payload);
                renderNotification(client, notify);
            }
            case EVENT_RECEIPT -> {
                final EventMessages.EventReceipt receipt = EventMessages.EventReceipt.decode(payload);
                LOGGER.debug("[Nexus] event receipt: type={} code={} message={}",
                        receipt.type(), receipt.code(), receipt.message());
            }
            case RESOURCE_PACK_PUSH -> {
                final ResourcePackMessages.ResourcePackPush push =
                        ResourcePackMessages.ResourcePackPush.decode(payload);
                LOGGER.debug("[Nexus] resource pack pushed: id={} url={} required={}",
                        push.id(), push.url(), push.required());
                // 本 Mod 不接管原版下载器；如实回执 DISCARDED，避免插件误判为已应用。
                final PacketSender sender = this.joinedSender;
                if (sender != null) {
                    sendFramed(sender, WireType.RESOURCE_PACK_RESULT,
                            new ResourcePackMessages.ResourcePackResult(push.id(),
                                    ResourcePackMessages.Result.DISCARDED,
                                    "delegated to vanilla resource-pack flow").encode());
                }
            }
            case PASSTHROUGH -> {
                final PassthroughMessages.Passthrough passthrough =
                        PassthroughMessages.Passthrough.decode(payload);
                final int length = passthrough.payload() == null ? 0 : passthrough.payload().length;
                LOGGER.debug("[Nexus] passthrough in: channel={} bytes={}",
                        passthrough.channel(), length);
            }
            case REGISTRY_DELTA -> {
                // 权威内容身份表：替换本地镜像，供渲染类 mod（如 jera/玉）查询 kind，
                // 不再把 CraftEngine 自定义物品误判为原版方块/物品。
                try {
                    final RenderMessages.RegistryDelta delta = RenderMessages.RegistryDelta.decode(payload);
                    final int count = RenderContentIndex.getInstance().applyDelta(delta);
                    LOGGER.debug("[Nexus] content registry applied: revision={} entries={}",
                            delta.revision(), count);
                } catch (final Throwable t) {
                    LOGGER.warn("[Nexus] malformed registry delta: {}", t.toString());
                }
            }
            case RENDER_PRELOAD -> {
                try {
                    final RenderMessages.RenderPreload preload = RenderMessages.RenderPreload.decode(payload);
                    final int unknown = RenderContentIndex.getInstance().markPreloaded(preload);
                    final PacketSender sender = this.joinedSender;
                    if (sender != null) {
                        sendFramed(sender, WireType.RENDER_ACK, new RenderMessages.RenderAck(
                                unknown == 0 ? RenderMessages.Status.OK : RenderMessages.Status.FAILED,
                                preload.revision(),
                                unknown == 0 ? "" : unknown + " id(s) missing from registry").encode());
                    }
                    LOGGER.debug("[Nexus] preload handled: revision={} ids={} unknown={}",
                            preload.revision(), preload.contentIds().size(), unknown);
                } catch (final Throwable t) {
                    LOGGER.warn("[Nexus] malformed preload request: {}", t.toString());
                }
            }
            default -> LOGGER.debug("[Nexus] unhandled wire type {}", type);
        }
    }

    /**
     * 把结构化通知渲染到原版 HUD（标题/副标题/动作栏）。
     * CHAT 与 TOAST 需要聊天/吐司组件 API，本 Mod 只记 debug，不伪装呈现。
     */
    private void renderNotification(final Minecraft client, final NotifyMessages.ServerNotify notify) {
        try {
            if (client == null || client.gui == null) {
                return;
            }
            final Hud hud = client.gui.hud;
            final String text = notify.body() == null || notify.body().isEmpty()
                    ? notify.title() : notify.body();
            switch (notify.kind()) {
                case NotifyMessages.Kind.TITLE -> {
                    hud.setTitle(Component.literal(notify.title()));
                    hud.setSubtitle(Component.literal(notify.body()));
                    hud.setTimes(10, Math.max(20, notify.durationMs() / 50), 20);
                }
                case NotifyMessages.Kind.SUBTITLE ->
                        hud.setSubtitle(Component.literal(text));
                case NotifyMessages.Kind.ACTIONBAR ->
                        hud.setOverlayMessage(Component.literal(text), false);
                default ->
                        LOGGER.debug("[Nexus] notification kind {} not rendered by this client mod",
                                notify.kind());
            }
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] failed to render notification: {}", t.toString());
        }
    }

}
