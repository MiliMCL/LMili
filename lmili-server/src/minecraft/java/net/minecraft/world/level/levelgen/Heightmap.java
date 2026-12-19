package net.minecraft.world.level.levelgen;

import com.mojang.logging.LogUtils;
import com.mojang.serialization.Codec;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.BitStorage;
import net.minecraft.util.ByIdMap;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;

public class Heightmap {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Predicate<BlockState> NOT_AIR = input -> !input.isAir();
    private static final Predicate<BlockState> MATERIAL_MOTION_BLOCKING = state -> state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP);
    private final BitStorage data;
    private final Predicate<BlockState> isOpaque;
    private final ChunkAccess chunk;
    // Paper start - optimise heightmap access
    private static final ThreadLocal<int[]> TEMP_ARRAY = ThreadLocal.withInitial(() -> {
        return new int[16*16];
    });

    // note: as it stands, max block height is currently 4096
    //       this will fit inside char
    //       additionally, for normal worlds (height = 384 or 256) the number of
    //       bytes used in the storage is 296 compared to this (512)
    private final char[] heightmapRaw = new char[16*16];
    // Paper end - optimise heightmap access

    public Heightmap(final ChunkAccess chunk, final Heightmap.Types heightmapType) {
        this.isOpaque = heightmapType.isOpaque();
        this.chunk = chunk;
        int heightBits = Mth.ceillog2(chunk.getHeight() + 1);
        this.data = new SimpleBitStorage(heightBits, 256);
    }

    public static void primeHeightmaps(final ChunkAccess chunk, final Set<Heightmap.Types> types) {
        if (!types.isEmpty()) {
            int size = types.size();
            List<Heightmap> allHeightmaps = new ObjectArrayList<>(size);

            for (Heightmap.Types type : types) {
                allHeightmaps.add(chunk.getOrCreateHeightmapUnprimed(type));
            }

            List<Heightmap> remainingHeightmaps = new ObjectArrayList<>(size);
            int highestSectionPosition = chunk.getHighestSectionPosition() + 16;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    remainingHeightmaps.clear();
                    remainingHeightmaps.addAll(allHeightmaps);

                    for (int y = highestSectionPosition - 1; y >= chunk.getMinY(); y--) {
                        pos.set(x, y, z);
                        BlockState state = chunk.getBlockState(pos);
                        if (!state.is(Blocks.AIR)) {
                            for (int i = 0; i < remainingHeightmaps.size(); i++) {
                                Heightmap heightmap = remainingHeightmaps.get(i);
                                if (heightmap.isOpaque.test(state)) {
                                    heightmap.setHeight(x, z, y + 1);
                                    remainingHeightmaps.remove(i);
                                    i--;
                                }
                            }

                            if (remainingHeightmaps.isEmpty()) {
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    public boolean update(final int localX, final int localY, final int localZ, final BlockState state) {
        int firstAvailable = this.getFirstAvailable(localX, localZ);
        if (localY <= firstAvailable - 2) {
            return false;
        }

        if (this.isOpaque.test(state)) {
            if (localY >= firstAvailable) {
                this.setHeight(localX, localZ, localY + 1);
                return true;
            }
        } else if (firstAvailable - 1 == localY) {
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

            for (int y = localY - 1; y >= this.chunk.getMinY(); y--) {
                pos.set(localX, y, localZ);
                if (this.isOpaque.test(this.chunk.getBlockState(pos))) {
                    this.setHeight(localX, localZ, y + 1);
                    return true;
                }
            }

            this.setHeight(localX, localZ, this.chunk.getMinY());
            return true;
        }

        return false;
    }

    public int getFirstAvailable(final int x, final int z) {
        return this.getFirstAvailable(getIndex(x, z));
    }

    public int getHighestTaken(final int x, final int z) {
        return this.getFirstAvailable(getIndex(x, z)) - 1;
    }

    private int getFirstAvailable(final int index) {
        return (int)this.heightmapRaw[index] + this.chunk.getMinY(); // Paper - optimise heightmap access
    }

    private void setHeight(final int x, final int z, final int height) {
        // Paper start - optimise heightmap access
        final int index = getIndex(x, z);
        final int value = height - this.chunk.getMinY();
        this.data.set(index, value);
        this.heightmapRaw[index] = (char)value;
        // Paper end - optimise heightmap access
    }

    public void setRawData(final ChunkAccess chunk, final Heightmap.Types type, final long[] data) {
        long[] rawData = this.data.getRaw();
        if (rawData.length == data.length) {
            System.arraycopy(data, 0, rawData, 0, data.length);
            // Paper start - optimise heightmap access
            final int[] tmp = TEMP_ARRAY.get();
            this.data.unpack(tmp);
            for (int i = 0, len = tmp.length; i < len; ++i) {
                this.heightmapRaw[i] = (char)tmp[i];
            }
            // Paper end - optimise heightmap access
        } else {
            if (!fun.bm.mili.config.modules.misc.DisableWarningConfig.disableHeightmapWarning)
                LOGGER.warn("Ignoring heightmap data for chunk {}, size does not match; expected: {}, got: {}", chunk.getPos(), rawData.length, data.length);
            primeHeightmaps(chunk, EnumSet.of(type));
        }
    }

    public long[] getRawData() {
        return this.data.getRaw();
    }

    private static int getIndex(final int x, final int z) {
        return x | (z << 4); // Paper - optimise heightmap access
    }

    public enum Types implements StringRepresentable {
        WORLD_SURFACE_WG(0, "WORLD_SURFACE_WG", Heightmap.Usage.WORLDGEN, Heightmap.NOT_AIR),
        WORLD_SURFACE(1, "WORLD_SURFACE", Heightmap.Usage.CLIENT, Heightmap.NOT_AIR),
        OCEAN_FLOOR_WG(2, "OCEAN_FLOOR_WG", Heightmap.Usage.WORLDGEN, Heightmap.MATERIAL_MOTION_BLOCKING),
        OCEAN_FLOOR(3, "OCEAN_FLOOR", Heightmap.Usage.LIVE_WORLD, Heightmap.MATERIAL_MOTION_BLOCKING),
        MOTION_BLOCKING(
            4, "MOTION_BLOCKING", Heightmap.Usage.CLIENT, input -> input.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP) || !input.getFluidState().isEmpty()
        ),
        MOTION_BLOCKING_NO_LEAVES(
            5,
            "MOTION_BLOCKING_NO_LEAVES",
            Heightmap.Usage.CLIENT,
            input -> input.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP_NO_LEAVES) || !input.getFluidState().isEmpty()
        );

        public static final Codec<Heightmap.Types> CODEC = StringRepresentable.fromEnum(Heightmap.Types::values);
        private static final IntFunction<Heightmap.Types> BY_ID = ByIdMap.continuous(t -> t.id, values(), ByIdMap.OutOfBoundsStrategy.ZERO);
        public static final StreamCodec<ByteBuf, Heightmap.Types> STREAM_CODEC = ByteBufCodecs.idMapper(BY_ID, t -> t.id);
        private final int id;
        private final String serializationKey;
        private final Heightmap.Usage usage;
        private final Predicate<BlockState> isOpaque;

        Types(final int id, final String serializationKey, final Heightmap.Usage usage, final Predicate<BlockState> isOpaque) {
            this.id = id;
            this.serializationKey = serializationKey;
            this.usage = usage;
            this.isOpaque = isOpaque;
        }

        public String getSerializationKey() {
            return this.serializationKey;
        }

        public boolean sendToClient() {
            return this.usage == Heightmap.Usage.CLIENT;
        }

        public boolean keepAfterWorldgen() {
            return this.usage != Heightmap.Usage.WORLDGEN;
        }

        public Predicate<BlockState> isOpaque() {
            return this.isOpaque;
        }

        @Override
        public String getSerializedName() {
            return this.serializationKey;
        }
    }

    public enum Usage {
        WORLDGEN,
        LIVE_WORLD,
        CLIENT;
    }
}
