package net.minecraft.network.protocol.game;

import com.google.common.collect.Lists;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Map.Entry;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

public class ClientboundLevelChunkPacketData {
    private static final StreamCodec<ByteBuf, Map<Heightmap.Types, long[]>> HEIGHTMAPS_STREAM_CODEC = ByteBufCodecs.map(
        size -> new EnumMap<>(Heightmap.Types.class), Heightmap.Types.STREAM_CODEC, ByteBufCodecs.LONG_ARRAY
    );
    private static final int TWO_MEGABYTES = 2097152; // Paper - diff on change - if this changes, update PacketEncoder
    public static final StreamCodec<RegistryFriendlyByteBuf, ClientboundLevelChunkPacketData> STREAM_CODEC = StreamCodec.composite(
        HEIGHTMAPS_STREAM_CODEC,
        p -> p.heightmaps,
        ByteBufCodecs.byteArray(TWO_MEGABYTES),
        p -> p.buffer,
        ClientboundLevelChunkPacketData.BlockEntityInfo.STREAM_CODEC.apply(ByteBufCodecs.list()),
        p -> p.blockEntitiesData,
        ClientboundLevelChunkPacketData::new
    );
    private final Map<Heightmap.Types, long[]> heightmaps;
    private final byte[] buffer;
    private final List<ClientboundLevelChunkPacketData.BlockEntityInfo> blockEntitiesData;
    // Paper start - Handle oversized block entities in chunks
    private final java.util.List<net.minecraft.network.protocol.Packet<?>> extraPackets = new java.util.ArrayList<>();
    private static final int BLOCK_ENTITY_LIMIT = Integer.getInteger("Paper.excessiveTELimit", 750);

    public List<net.minecraft.network.protocol.Packet<?>> getExtraPackets() {
        return this.extraPackets;
    }
    // Paper end - Handle oversized block entities in chunks
    // Paper start - Async-Anti-Xray - Ready flag for the connection
    private volatile boolean ready = true;

    public boolean isReady() {
        return this.ready;
    }

    public void setReady(final boolean ready) {
        this.ready = ready;
    }
    // Paper end - Async-Anti-Xray - Ready flag for the connection

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray - Add chunk packet info
    public ClientboundLevelChunkPacketData(final LevelChunk levelChunk) {
        // Paper start - Anti-Xray - Add chunk packet info
        this(levelChunk, null);
    }
    public ClientboundLevelChunkPacketData(final LevelChunk levelChunk, final io.papermc.paper.antixray.ChunkPacketInfo<net.minecraft.world.level.block.state.BlockState> chunkPacketInfo) {
        // Paper end - Anti-Xray - Add chunk packet info
        this.heightmaps = levelChunk.getHeightmaps()
            .stream()
            .filter(entryx -> ((Heightmap.Types)entryx.getKey()).sendToClient())
            .collect(Collectors.toMap(Entry::getKey, entryx -> (long[])((Heightmap)entryx.getValue()).getRawData().clone()));
        this.buffer = new byte[calculateChunkSize(levelChunk)];
        // Paper start - Anti-Xray - Add chunk packet info
        if (chunkPacketInfo != null) {
            chunkPacketInfo.setBuffer(this.buffer);
        }
        extractChunkData(new FriendlyByteBuf(this.getWriteBuffer()), levelChunk, chunkPacketInfo);
        this.blockEntitiesData = Lists.newArrayList();
        int totalTileEntities = 0; // Paper - Handle oversized block entities in chunks

        for (Entry<BlockPos, BlockEntity> entry : levelChunk.getBlockEntities().entrySet()) {
            // Paper start - Handle oversized block entities in chunks
            if (++totalTileEntities > BLOCK_ENTITY_LIMIT) {
                net.minecraft.network.protocol.Packet<ClientGamePacketListener> packet = entry.getValue().getUpdatePacket();
                if (packet != null) {
                    this.extraPackets.add(packet);
                    continue;
                }
            }
            // Paper end - Handle oversized block entities in chunks
            this.blockEntitiesData.add(ClientboundLevelChunkPacketData.BlockEntityInfo.create(entry.getValue()));
        }
    }

    private ClientboundLevelChunkPacketData(
        final Map<Heightmap.Types, long[]> heightmaps, final byte[] buffer, final List<ClientboundLevelChunkPacketData.BlockEntityInfo> blockEntitiesData
    ) {
        this.heightmaps = heightmaps;
        this.buffer = buffer;
        this.blockEntitiesData = blockEntitiesData;
    }

    private static int calculateChunkSize(final LevelChunk chunk) {
        int total = 0;

        for (LevelChunkSection section : chunk.getSections()) {
            total += section.getSerializedSize();
        }

        return total;
    }

    private ByteBuf getWriteBuffer() {
        ByteBuf buffer = Unpooled.wrappedBuffer(this.buffer);
        buffer.writerIndex(0);
        return buffer;
    }

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray - Add chunk packet info
    public static void extractChunkData(final FriendlyByteBuf buffer, final LevelChunk chunk) {
        // Paper start - Anti-Xray - Add chunk packet info
        extractChunkData(buffer, chunk, null);
    }
    public static void extractChunkData(final FriendlyByteBuf buffer, final LevelChunk chunk, final io.papermc.paper.antixray.ChunkPacketInfo<net.minecraft.world.level.block.state.BlockState> chunkPacketInfo) {
        int chunkSectionIndex = 0;
        for (LevelChunkSection section : chunk.getSections()) {
            section.write(buffer, chunkPacketInfo, chunkSectionIndex);
            chunkSectionIndex++;
            // Paper end - Anti-Xray - Add chunk packet info
        }

        if (buffer.writerIndex() != buffer.capacity()) {
            throw new IllegalStateException("Didn't fill chunk buffer: expected " + buffer.capacity() + " bytes, got " + buffer.writerIndex());
        }
    }

    public void forEachBlockEntityTag(final int chunkX, final int chunkZ, final ClientboundLevelChunkPacketData.BlockEntityTagOutput output) {
        int baseX = 16 * chunkX;
        int baseZ = 16 * chunkZ;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (ClientboundLevelChunkPacketData.BlockEntityInfo data : this.blockEntitiesData) {
            int unpackedX = baseX + SectionPos.sectionRelative(data.packedXZ >> 4);
            int unpackedZ = baseZ + SectionPos.sectionRelative(data.packedXZ);
            pos.set(unpackedX, data.y, unpackedZ);
            output.accept(pos, data.type, data.tag.orElse(null));
        }
    }

    public FriendlyByteBuf getReadBuffer() {
        return new FriendlyByteBuf(Unpooled.wrappedBuffer(this.buffer));
    }

    public Map<Heightmap.Types, long[]> getHeightmaps() {
        return this.heightmaps;
    }

    private record BlockEntityInfo(byte packedXZ, short y, BlockEntityType<?> type, Optional<CompoundTag> tag) {
        public static final StreamCodec<RegistryFriendlyByteBuf, ClientboundLevelChunkPacketData.BlockEntityInfo> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.BYTE,
            ClientboundLevelChunkPacketData.BlockEntityInfo::packedXZ,
            ByteBufCodecs.SHORT,
            ClientboundLevelChunkPacketData.BlockEntityInfo::y,
            ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE),
            ClientboundLevelChunkPacketData.BlockEntityInfo::type,
            ByteBufCodecs.OPTIONAL_COMPOUND_TAG,
            ClientboundLevelChunkPacketData.BlockEntityInfo::tag,
            ClientboundLevelChunkPacketData.BlockEntityInfo::new
        );

        private static ClientboundLevelChunkPacketData.BlockEntityInfo create(final BlockEntity blockEntity) {
            CompoundTag tag = blockEntity.getUpdateTag(blockEntity.getLevel().registryAccess());
            BlockPos pos = blockEntity.getBlockPos();
            int xz = SectionPos.sectionRelative(pos.getX()) << 4 | SectionPos.sectionRelative(pos.getZ());
            blockEntity.sanitizeSentNbt(tag); // Paper - Sanitize sent data
            return new ClientboundLevelChunkPacketData.BlockEntityInfo(
                (byte)xz, (short)pos.getY(), blockEntity.getType(), tag.isEmpty() ? Optional.empty() : Optional.of(tag)
            );
        }
    }

    @FunctionalInterface
    public interface BlockEntityTagOutput {
        void accept(BlockPos pos, BlockEntityType<?> type, @Nullable CompoundTag tag);
    }
}
