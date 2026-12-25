package fun.bm.mili.nexus.protocol;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Nexus 自定义负载载体（客户端镜像）—— 频道 {@code lmili:nexus} 的原始字节帧。
 *
 * <p>与服务端同名类逐字段一致：帧字节流编解码、类型标识、频道常量。客户端侧通过
 * Fabric API 的 networking 模块注册接收与发送；线格式本身由 {@link NexusFramer} 负责。
 */
public record NexusPayload(byte[] data) implements CustomPacketPayload {

    /** Nexus 频道负载类型（与服务端同值）。 */
    public static final CustomPacketPayload.Type<NexusPayload> TYPE =
            new CustomPacketPayload.Type<>(Identifier.parse(NexusProtocol.CHANNEL_ID));

    /** 帧字节编解码：写入/读取剩余全部字节。 */
    public static final StreamCodec<FriendlyByteBuf, NexusPayload> CODEC = CustomPacketPayload.codec(
            (payload, buffer) -> buffer.writeByteArray(payload.data()),
            buffer -> new NexusPayload(buffer.readByteArray()));

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
