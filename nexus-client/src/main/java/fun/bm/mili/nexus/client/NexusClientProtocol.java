package fun.bm.mili.nexus.client;

import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.protocol.NexusFramer;
import fun.bm.mili.nexus.protocol.NexusProtocol;
import fun.bm.mili.nexus.protocol.WireType;

import java.util.List;

/**
 * 客户端协议外观 —— 客户端 Mod 与线协议之间的唯一桥接层。
 *
 * <p>只封装与服务端一致的纯 Java 逻辑：构造握手负载、封帧/解帧、解析 Welcome/Error。
 * 不含任何 Minecraft/Fabric 类型，因此可在没有映射的环境下编译与单元测试
 * （见 {@code NexusClientProtocolTest}）。
 *
 * <p>本类只负责纯 Java 协议逻辑，不包含任何 Minecraft/Fabric 类型；MC 交互层由
 * {@link NexusClientMod} 承担：进入服务器时把 HELLO 逻辑负载封帧后送入原版
 * {@code custom_payload} 通道，收到下行帧时解码并路由到聊天栏反馈或 debug 日志。
 */
public final class NexusClientProtocol {

    private final NexusFramer framer = new NexusFramer();
    private volatile long lastSessionId = -1L;

    /** 频道标识（与服务端一致）。 */
    public String channelId() {
        return NexusProtocol.CHANNEL_ID;
    }

    /** 线格式主版本。 */
    public int protocolVersion() {
        return NexusProtocol.PROTOCOL_VERSION;
    }

    /** 最近一次 WELCOME 回传的会话随机标识（未握手为 -1）。 */
    public long lastSessionId() {
        return this.lastSessionId;
    }

    /**
     * 构造 HELLO 逻辑负载（未封帧），使用服务端同值的上限与随机连接标识。
     *
     * @param serviceMask 客户端请求开通的服务位掩码（{@link fun.bm.mili.nexus.protocol.CapabilitySet}）
     */
    public byte[] buildHelloPayload(final int serviceMask) {
        return buildHelloPayload(serviceMask, NexusProtocol.MAX_REASSEMBLED_BYTES,
                java.util.concurrent.ThreadLocalRandom.current().nextLong());
    }

    /** 构造 HELLO 逻辑负载（确定性参数，供测试与特殊场景使用）。 */
    public byte[] buildHelloPayload(final int serviceMask, final int maxMessageBytes, final long clientNonce) {
        final HandshakeMessages.Hello hello = new HandshakeMessages.Hello(
                NexusProtocol.PROTOCOL_MAJOR,
                NexusProtocol.PROTOCOL_MINOR,
                // Mili start - fix（S-35）：声明客户端自己的实现能力，而不是照搬服务端全集
                NexusProtocol.CLIENT_CAPABILITIES,
                NexusProtocol.SERVER_IMPLEMENTATION,
                serviceMask,
                maxMessageBytes,
                clientNonce);
        return hello.encode();
    }

    /** 把逻辑负载编码为 1..N 个可发送帧。 */
    public List<byte[]> encode(final WireType type, final int sequenceId, final byte[] payload) {
        return this.framer.encode(type, sequenceId, payload);
    }

    /** 解码一帧；分片未收齐返回 {@link NexusFramer.DecodeKind#PENDING}。 */
    public NexusFramer.Decoded decode(final byte[] raw) {
        return this.framer.decode(raw);
    }

    /** 解析服务端 WELCOME 逻辑负载，并记录本次会话的随机标识。 */
    public HandshakeMessages.Welcome parseWelcome(final byte[] payload) {
        final HandshakeMessages.Welcome welcome = HandshakeMessages.Welcome.decode(payload);
        this.lastSessionId = welcome.sessionId();
        return welcome;
    }

    /** 解析服务端 ERROR 逻辑负载。 */
    public HandshakeMessages.ErrorEnvelope parseError(final byte[] payload) {
        return HandshakeMessages.ErrorEnvelope.decode(payload);
    }

    /**
     * 会话结束时清空未完成重组与本地会话标识（Mili start - fix：S-36）。
     *
     * <p>此前只清 framer，{@link #lastSessionId} 仍保留上一条连接的 sessionId；
     * 断线后读取会得到过期值而不是「未握手」的 -1。</p>
     */
    public void clear() {
        this.framer.clear();
        this.lastSessionId = -1L;
    }
}
