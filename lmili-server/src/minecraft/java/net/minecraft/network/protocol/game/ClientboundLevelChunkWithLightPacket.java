package net.minecraft.network.protocol.game;

import java.util.BitSet;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.jspecify.annotations.Nullable;

public record ClientboundLevelChunkWithLightPacket(int x, int z, ClientboundLevelChunkPacketData chunkData, ClientboundLightUpdatePacketData lightData)
    implements Packet<ClientGamePacketListener> {
    public static final StreamCodec<RegistryFriendlyByteBuf, ClientboundLevelChunkWithLightPacket> STREAM_CODEC = StreamCodec.composite(
        ByteBufCodecs.INT,
        ClientboundLevelChunkWithLightPacket::x,
        ByteBufCodecs.INT,
        ClientboundLevelChunkWithLightPacket::z,
        ClientboundLevelChunkPacketData.STREAM_CODEC,
        ClientboundLevelChunkWithLightPacket::chunkData,
        ClientboundLightUpdatePacketData.STREAM_CODEC,
        ClientboundLevelChunkWithLightPacket::lightData,
        ClientboundLevelChunkWithLightPacket::new
    );
    // Paper start - Async-Anti-Xray - Ready flag for the connection, add chunk packet info
    @Override
    public boolean isReady() {
        return this.chunkData.isReady();
    }

    public void setReady(final boolean ready) {
        this.chunkData.setReady(ready);
    }
    // Paper end - Async-Anti-Xray - Ready flag for the connection, add chunk packet info

    @Deprecated @io.papermc.paper.annotation.DoNotUse // Paper - Anti-Xray
    public ClientboundLevelChunkWithLightPacket(
        final LevelChunk levelChunk,
        final LevelLightEngine lightEngine,
        final @Nullable BitSet skyChangedLightSectionFilter,
        final @Nullable BitSet blockChangedLightSectionFilter
    ) {
        // Paper start - Anti-Xray
        this(levelChunk, lightEngine, skyChangedLightSectionFilter, blockChangedLightSectionFilter, true);
    }
    public ClientboundLevelChunkWithLightPacket(
        final LevelChunk levelChunk,
        final LevelLightEngine lightEngine,
        final @Nullable BitSet skyChangedLightSectionFilter,
        final @Nullable BitSet blockChangedLightSectionFilter,
        final boolean modifyBlocks
    ) {
        // Paper end - Anti-Xray
        ChunkPos chunkPos = levelChunk.getPos();
        io.papermc.paper.antixray.ChunkPacketInfo<net.minecraft.world.level.block.state.BlockState> chunkPacketInfo = modifyBlocks ? levelChunk.getLevel().chunkPacketBlockController.getChunkPacketInfo(levelChunk) : null; // Paper - Anti-Xray
        this(
            chunkPos.x(),
            chunkPos.z(),
            new ClientboundLevelChunkPacketData(levelChunk, chunkPacketInfo), // Paper - Anti-Xray
            new ClientboundLightUpdatePacketData(chunkPos, lightEngine, skyChangedLightSectionFilter, blockChangedLightSectionFilter)
        );
        // Paper start - Anti-Xray - Modify blocks
        if (chunkPacketInfo != null) {
            chunkPacketInfo.setChunkPacket(this);
            this.setReady(false);
        }
        levelChunk.getLevel().chunkPacketBlockController.modifyBlocks(this, chunkPacketInfo);
        // Paper end - Anti-Xray - Modify blocks
    }

    @Override
    public PacketType<ClientboundLevelChunkWithLightPacket> type() {
        return GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT;
    }

    @Override
    public void handle(final ClientGamePacketListener listener) {
        listener.handleLevelChunkWithLight(this);
    }

    // Paper start - Handle oversized block entities in chunks
    @Override
    public java.util.List<Packet<?>> getExtraPackets() {
        return this.chunkData.getExtraPackets();
    }
    // Paper end - Handle oversized block entities in chunks
}
