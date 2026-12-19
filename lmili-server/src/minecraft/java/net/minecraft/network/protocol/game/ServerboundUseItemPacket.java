package net.minecraft.network.protocol.game;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.world.InteractionHand;

// Paper start - timestamp of use item packet
public record ServerboundUseItemPacket(InteractionHand hand, int sequence, float yRot, float xRot, long timestamp) implements Packet<ServerGamePacketListener> {
    public ServerboundUseItemPacket(final InteractionHand hand, final int sequence, final float yRot, final float xRot) {
        this(hand, sequence, yRot, xRot, System.currentTimeMillis());
    }
// Paper end - timestamp of use item packet
    public static final StreamCodec<FriendlyByteBuf, ServerboundUseItemPacket> STREAM_CODEC = StreamCodec.composite(
        InteractionHand.STREAM_CODEC,
        ServerboundUseItemPacket::hand,
        ByteBufCodecs.VAR_INT,
        ServerboundUseItemPacket::sequence,
        ByteBufCodecs.FLOAT,
        ServerboundUseItemPacket::yRot,
        ByteBufCodecs.FLOAT,
        ServerboundUseItemPacket::xRot,
        ServerboundUseItemPacket::new
    );

    @Override
    public PacketType<ServerboundUseItemPacket> type() {
        return GamePacketTypes.SERVERBOUND_USE_ITEM;
    }

    @Override
    public void handle(final ServerGamePacketListener listener) {
        listener.handleUseItem(this);
    }
}
