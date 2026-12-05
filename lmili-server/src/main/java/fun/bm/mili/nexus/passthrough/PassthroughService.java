package fun.bm.mili.nexus.passthrough;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import org.slf4j.Logger;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 通用透传服务 —— 插件自定义 {@code channel} 的双向字节通道。
 *
 * <p>入站帧按 {@code channel} 路由到已注册处理器；出站由插件直接指定目标会话。
 * 载荷上限 {@link PassthroughMessages#MAX_PAYLOAD_BYTES}，超出在编码前即拒绝，
 * 不会进入 framer。
 */
public final class PassthroughService {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 入站透传事件。 */
    public record NexusPassthrough(UUID playerId, String playerName, String channel, byte[] payload) {
    }

    /** 入站处理器。 */
    @FunctionalInterface
    public interface Handler {
        void handle(NexusPassthrough passthrough);
    }

    /** 注册句柄：关闭即注销。 */
    public static final class Registration implements AutoCloseable {
        private final PassthroughService service;
        private final String channel;
        private final Object token;
        private final Handler handler;
        private volatile boolean closed;

        private Registration(final PassthroughService service, final String channel,
                             final Object token, final Handler handler) {
            this.service = service;
            this.channel = channel;
            this.token = token;
            this.handler = handler;
        }

        public String channel() {
            return this.channel;
        }

        @Override
        public void close() {
            this.closed = true;
            this.service.remove(this.channel, this);
        }
    }

    private final NexusManager manager;
    private final ConcurrentHashMap<String, List<Registration>> handlers = new ConcurrentHashMap<>();
    private final LongAdder inbound = new LongAdder();
    private final LongAdder outbound = new LongAdder();
    private final LongAdder failures = new LongAdder();

    public PassthroughService(final NexusManager manager) {
        this.manager = manager;
    }

    public boolean isRunning() {
        return this.manager != null && this.manager.isEnabled();
    }

    /** 注册一个通道处理器。 */
    public Registration register(final String channel, final Object token, final Handler handler) {
        if (channel == null || channel.isEmpty() || handler == null) {
            throw new IllegalArgumentException("channel and handler must not be empty/null");
        }
        final Registration registration = new Registration(this, channel, token, handler);
        this.handlers.computeIfAbsent(channel, key -> new CopyOnWriteArrayList<>()).add(registration);
        return registration;
    }

    /** 便捷重载：无宿主 token。 */
    public Registration register(final String channel, final Handler handler) {
        return register(channel, null, handler);
    }

    /** 按宿主 token 注销其全部通道处理器。 */
    public void unregisterAll(final Object token) {
        if (token == null) {
            return;
        }
        for (final List<Registration> registrations : this.handlers.values()) {
            registrations.removeIf(registration -> registration.token == token);
        }
    }

    private void remove(final String channel, final Registration registration) {
        final List<Registration> registrations = this.handlers.get(channel);
        if (registrations != null) {
            registrations.remove(registration);
        }
    }

    /** 处理一条入站透传帧（由管理器调用）。 */
    public void handleInbound(final NexusSession sender, final byte[] payload) {
        if (!isRunning()) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "passthrough disabled");
            return;
        }
        // Mili start - fix: 兑现模块级开关（改造前 passthroughEnabled 无消费方）
        if (!NexusConfig.passthroughEnabled) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "passthrough disabled by configuration");
            return;
        }
        if (!sender.hasCapability(CapabilitySet.PASSTHROUGH)) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "passthrough capability not negotiated");
            return;
        }
        final PassthroughMessages.Passthrough message;
        try {
            message = PassthroughMessages.Passthrough.decode(payload);
        } catch (final Throwable t) {
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad passthrough frame");
            return;
        }
        this.inbound.increment();
        final NexusPassthrough view = new NexusPassthrough(sender.playerId(), sender.playerName(),
                message.channel(), message.payload());
        final List<Registration> registrations = this.handlers.get(message.channel());
        if (registrations == null) {
            LOGGER.debug("[Nexus][Passthrough] no handler for channel '{}'", message.channel());
            return;
        }
        for (final Registration registration : registrations) {
            if (registration.closed) {
                continue;
            }
            try {
                registration.handler.handle(view);
            } catch (final Throwable t) {
                this.failures.increment();
                LOGGER.debug("[Nexus][Passthrough] handler for '{}' failed: {}",
                        message.channel(), t.toString());
            }
        }
    }

    /** 向指定玩家发送自定义透传帧。 */
    public boolean send(final UUID playerId, final String channel, final byte[] payload) {
        if (!isRunning()) {
            return false;
        }
        if (!NexusConfig.passthroughEnabled) {
            return false;
        }
        if (payload != null && payload.length > PassthroughMessages.MAX_PAYLOAD_BYTES) {
            return false;
        }
        final NexusSession session = this.manager.sessionFor(playerId);
        if (session == null || !session.isHandshaked()
                || !session.hasCapability(CapabilitySet.PASSTHROUGH)) {
            return false;
        }
        final boolean ok = session.send(WireType.PASSTHROUGH,
                new PassthroughMessages.Passthrough(channel, payload).encode());
        if (ok) {
            this.outbound.increment();
        }
        return ok;
    }

    public int handlerCount() {
        int total = 0;
        for (final List<Registration> registrations : this.handlers.values()) {
            total += registrations.size();
        }
        return total;
    }

    public String diagnostics() {
        return String.format("handlers=%d inbound=%d outbound=%d failures=%d",
                handlerCount(), this.inbound.sum(), this.outbound.sum(), this.failures.sum());
    }

    public void shutdown() {
        this.handlers.clear();
    }
}
