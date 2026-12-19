package net.minecraft.world.level.chunk;

import java.util.List;

public interface Configuration {
    boolean alwaysRepack();

    int bitsInMemory();

    int bitsInStorage();

    <T> Palette<T> createPalette(Strategy<T> strategy, List<T> paletteEntries);

    record Global(@Override int bitsInMemory, @Override int bitsInStorage) implements Configuration {
        @Override
        public boolean alwaysRepack() {
            return true;
        }

        @Override
        public <T> Palette<T> createPalette(final Strategy<T> strategy, final List<T> paletteEntries) {
            return strategy.globalPalette();
        }
    }

    record Simple(Palette.Factory factory, int bits) implements Configuration {
        @Override
        public boolean alwaysRepack() {
            return false;
        }

        @Override
        public <T> Palette<T> createPalette(final Strategy<T> strategy, final List<T> paletteEntries) {
            // Paper start - optimise palette reads
            // Force use of hash palette everywhere to eliminate indirection during palette use.
            // The hash palette will internally switch to a linear lookup under a given threshold
            // for Palette#idFor calls, preserving linear performance.
            return ca.spottedleaf.moonrise.patches.fast_palette.FastHashMapPalette.create(this.bits, paletteEntries);
            // Paper end - optimise palette reads
        }

        @Override
        public int bitsInMemory() {
            return this.bits;
        }

        @Override
        public int bitsInStorage() {
            return this.bits;
        }
    }
}
