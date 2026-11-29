package net.minecraft.network.protocol.common.custom;

import io.netty.buffer.ByteBuf;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.codec.StreamDecoder;
import net.minecraft.network.codec.StreamMemberEncoder;
import net.minecraft.resources.Identifier;

public interface CustomPacketPayload {
    CustomPacketPayload.Type<? extends CustomPacketPayload> type();

    static <B extends ByteBuf, T extends CustomPacketPayload> StreamCodec<B, T> codec(final StreamMemberEncoder<B, T> writer, final StreamDecoder<B, T> reader) {
        return StreamCodec.ofMember(writer, reader);
    }

    static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> createType(final String id) {
        return new CustomPacketPayload.Type<>(Identifier.withDefaultNamespace(id));
    }

    static <B extends FriendlyByteBuf> StreamCodec<B, CustomPacketPayload> codec(
        final CustomPacketPayload.FallbackProvider<B> fallback, final List<CustomPacketPayload.TypeAndCodec<? super B, ?>> types
    ) {
        // Lmili start - Nexus: 官方只登记 BrandPayload，其它类型会被 FallbackProvider 降级为
        // DiscardedPayload（字节丢弃）。这里把 Nexus 的 TypeAndCodec 并入类型表，使
        // lmili:nexus 帧在收发两端都能以带数据的载荷对象编解码；其余行为保持原版。
        final Map<Identifier, StreamCodec<? super B, ? extends CustomPacketPayload>> merged = new LinkedHashMap<>();
        for (final CustomPacketPayload.TypeAndCodec<? super B, ?> typeAndCodec : types) {
            merged.put(typeAndCodec.type().id(), typeAndCodec.codec());
        }
        if (!merged.containsKey(fun.bm.mili.nexus.protocol.NexusPayload.TYPE.id())) {
            merged.put(
                fun.bm.mili.nexus.protocol.NexusPayload.TYPE.id(),
                (StreamCodec<? super B, ? extends CustomPacketPayload>) (StreamCodec<?, ?>) fun.bm.mili.nexus.protocol.NexusPayload.CODEC
            );
        }
        final Map<Identifier, StreamCodec<? super B, ? extends CustomPacketPayload>> idToType = Map.copyOf(merged);
        // Lmili end
        return new StreamCodec<B, CustomPacketPayload>() {
            private StreamCodec<? super B, ? extends CustomPacketPayload> findCodec(final Identifier typeId) {
                StreamCodec<? super B, ? extends CustomPacketPayload> codec = idToType.get(typeId);
                return codec != null ? codec : fallback.create(typeId);
            }

            private <T extends CustomPacketPayload> void writeCap(final B output, final CustomPacketPayload.Type<T> type, final CustomPacketPayload payload) {
                output.writeIdentifier(type.id());
                StreamCodec<B, T> codec = (StreamCodec<B, T>)this.findCodec(type.id);
                codec.encode(output, (T)payload);
            }

            @Override
            public void encode(final B output, final CustomPacketPayload value) {
                this.writeCap(output, value.type(), value);
            }

            @Override
            public CustomPacketPayload decode(final B input) {
                Identifier identifier = input.readIdentifier();
                return (CustomPacketPayload)this.findCodec(identifier).decode(input);
            }
        };
    }

    interface FallbackProvider<B extends FriendlyByteBuf> {
        StreamCodec<B, ? extends CustomPacketPayload> create(Identifier typeId);
    }

    record Type<T extends CustomPacketPayload>(Identifier id) {
    }

    record TypeAndCodec<B extends FriendlyByteBuf, T extends CustomPacketPayload>(CustomPacketPayload.Type<T> type, StreamCodec<B, T> codec) {
    }
}
