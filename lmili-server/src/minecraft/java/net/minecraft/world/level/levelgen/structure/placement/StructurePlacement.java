package net.minecraft.world.level.levelgen.structure.placement;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;

public interface StructurePlacement {
    Codec<StructurePlacement> CODEC = BuiltInRegistries.STRUCTURE_PLACEMENT.byNameCodec().dispatch(StructurePlacement::codec, c -> c);

    // Paper start - Add missing structure set seed configs
    @Deprecated @io.papermc.paper.annotation.DoNotUse
    default boolean isStructureChunk(ChunkGeneratorStructureState state, int sourceX, int sourceZ) {
        return isStructureChunk(state, sourceX, sourceZ, null);
    }
    boolean isStructureChunk(ChunkGeneratorStructureState state, int sourceX, int sourceZ, final net.minecraft.resources.@org.jspecify.annotations.Nullable ResourceKey<net.minecraft.world.level.levelgen.structure.StructureSet> structureSet);
    // Paper end - Add missing structure set seed configs

    default boolean applyAdditionalChunkRestrictions(final int sourceX, final int sourceZ, final long levelSeed, final @org.jspecify.annotations.Nullable Integer saltOverride) { // Paper - Add missing structure set seed configs
        return true;
    }

    default BlockPos getLocatePos(final ChunkPos chunkPos) {
        return new BlockPos(chunkPos.getMinBlockX(), 0, chunkPos.getMinBlockZ()).offset(this.locateOffset());
    }

    default Vec3i locateOffset() {
        return Vec3i.ZERO;
    }

    MapCodec<? extends StructurePlacement> codec();
}
