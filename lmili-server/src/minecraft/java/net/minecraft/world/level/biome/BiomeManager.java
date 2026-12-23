package net.minecraft.world.level.biome;

import com.google.common.hash.Hashing;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.util.LinearCongruentialGenerator;
import net.minecraft.util.Mth;

public class BiomeManager {
    public static final int CHUNK_CENTER_QUART = QuartPos.fromBlock(8);
    private static final int ZOOM_BITS = 2;
    private static final int ZOOM = 4;
    private static final int ZOOM_MASK = 3;
    private final BiomeResolver noiseBiomeSource;
    private final long biomeZoomSeed;
    private static final double maxOffset = 0.4500000001D; // Leaf - Carpet-Fixes - Optimized getBiome method

    public BiomeManager(final BiomeResolver noiseBiomeSource, final long seed) {
        this.noiseBiomeSource = noiseBiomeSource;
        this.biomeZoomSeed = seed;
    }

    public static long obfuscateSeed(final long seed) {
        return Hashing.sha256().hashLong(seed).asLong();
    }

    public BiomeManager withDifferentSource(final BiomeResolver biomeSource) {
        return new BiomeManager(biomeSource, this.biomeZoomSeed);
    }

    // Mili start - perf(P0): ThreadLocal biome memoization. Chunk biome
    // (quart) data is immutable after generation except /fillbiome, and the
    // zoomed getBiome is a pure function of block pos + seed; spawn checks
    // re-query the same positions many times per tick. Direct-mapped cache
    // per thread (race-free across slice workers), wholesale expiry after
    // 1s wall time bounds /fillbiome staleness: an entry lives at most ~1s
    // plus until this thread's next getBiome call after expiry (expiry is
    // only checked on query), so a /fillbiome change is visible to a given
    // thread within ~1s of its next query, not instantly. Key includes
    // manager identity via per-instance ThreadLocal storage.
    // Memory bound: per thread per BiomeManager instance, 4096 slots of
    // long keys (32 KiB) + Holder refs (~16-32 KiB); managers are per-level
    // (a handful), so worst case is that bound x levels x querying threads.
    // Values of a discarded manager (withDifferentSource) stay in pooled
    // threads' ThreadLocal maps until expunged on later ThreadLocal access.
    private static final int BIOME_CACHE_SIZE = 4096;
    private final ThreadLocal<long[]> biomeCacheKeys = ThreadLocal.withInitial(() -> new long[BIOME_CACHE_SIZE]);
    @SuppressWarnings("unchecked")
    private final ThreadLocal<Holder<Biome>[]> biomeCacheValues =
            ThreadLocal.withInitial(() -> new Holder[BIOME_CACHE_SIZE]);
    private final ThreadLocal<long[]> biomeCacheStamp = ThreadLocal.withInitial(() -> new long[1]);

    private static long packPos(final int x, final int y, final int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    // Mili: packPos is 26+26+12 bits; coordinates outside the representable
    // ranges below would wrap and alias a different position's cache entry
    // (returning its biome). Such positions bypass the cache entirely
    // instead of being cached under a wrapped key. Vanilla world border
    // (+/-30M) is inside the x/z range; y is the tight one for datapack
    // dimensions taller than 4096 blocks.
    private static boolean packablePos(final int x, final int y, final int z) {
        return x >= -(1 << 25) && x < (1 << 25)
            && z >= -(1 << 25) && z < (1 << 25)
            && y >= -(1 << 11) && y < (1 << 11);
    }

    public Holder<Biome> getBiome(final BlockPos pos) {
        return this.getBiome(pos.getX(), pos.getY(), pos.getZ());
    }
    // Mili end

    // Mili start - perf(P0): cached entry, see biomeCacheKeys.
    public Holder<Biome> getBiome(final int blockX, final int blockY, final int blockZ) {
        if (!packablePos(blockX, blockY, blockZ)) {
            return this.getBiomeUncached(blockX, blockY, blockZ);
        }
        final long key = packPos(blockX, blockY, blockZ);
        final int slot = (int) ((key ^ (key >>> 33)) & (BIOME_CACHE_SIZE - 1));
        final long[] stamp = this.biomeCacheStamp.get();
        final long now = System.nanoTime();
        final Holder<Biome>[] values = this.biomeCacheValues.get();
        if (now - stamp[0] > 1_000_000_000L) {
            java.util.Arrays.fill(values, null);
            stamp[0] = now;
        }
        final long[] keys = this.biomeCacheKeys.get();
        if (keys[slot] == key) {
            final Holder<Biome> cached = values[slot];
            if (cached != null) {
                return cached;
            }
        }
        final Holder<Biome> result = this.getBiomeUncached(blockX, blockY, blockZ);
        keys[slot] = key;
        values[slot] = result;
        return result;
    }
    // Mili end

    // Leaf start - Carpet-Fixes - Optimized getBiome method
    private Holder<Biome> getBiomeUncached(final int blockX, final int blockY, final int blockZ) {
        int xMinus2 = blockX - 2;
        int yMinus2 = blockY - 2;
        int zMinus2 = blockZ - 2;
        int x = xMinus2 >> 2; // BlockPos to BiomePos
        int y = yMinus2 >> 2;
        int z = zMinus2 >> 2;
        double quartX = (double) (xMinus2 & 3) / 4.0; // quartLocal divided by 4
        double quartY = (double) (yMinus2 & 3) / 4.0; // 0/4, 1/4, 2/4, 3/4
        double quartZ = (double) (zMinus2 & 3) / 4.0; // [0, 0.25, 0.5, 0.75]
        int smallestX = 0;
        double smallestDist = Double.POSITIVE_INFINITY;
        for (int biomeX = 0; biomeX < 8; ++biomeX) {
            boolean everyOtherQuad = (biomeX & 4) == 0; // 1 1 1 1 0 0 0 0
            boolean everyOtherPair = (biomeX & 2) == 0; // 1 1 0 0 1 1 0 0
            boolean everyOther = (biomeX & 1) == 0; // 1 0 1 0 1 0 1 0
            double quartXX = everyOtherQuad ? quartX : quartX - 1.0; //[-1.0,-0.75,-0.5,-0.25,0.0,0.25,0.5,0.75]
            double quartYY = everyOtherPair ? quartY : quartY - 1.0;
            double quartZZ = everyOther ? quartZ : quartZ - 1.0;

            //This code block is new
            double maxQuartYY = 0.0, maxQuartZZ = 0.0;
            if (biomeX != 0) {
                maxQuartYY = Mth.square(Math.max(quartYY + maxOffset, Math.abs(quartYY - maxOffset)));
                maxQuartZZ = Mth.square(Math.max(quartZZ + maxOffset, Math.abs(quartZZ - maxOffset)));
                double maxQuartXX = Mth.square(Math.max(quartXX + maxOffset, Math.abs(quartXX - maxOffset)));
                if (smallestDist < maxQuartXX + maxQuartYY + maxQuartZZ) continue;
            }
            int xx = everyOtherQuad ? x : x + 1;
            int yy = everyOtherPair ? y : y + 1;
            int zz = everyOther ? z : z + 1;

            //I transferred the code from method_38106 to here, so I could call continue halfway through
            long seed = LinearCongruentialGenerator.next(this.biomeZoomSeed, xx);
            seed = LinearCongruentialGenerator.next(seed, yy);
            seed = LinearCongruentialGenerator.next(seed, zz);
            seed = LinearCongruentialGenerator.next(seed, xx);
            seed = LinearCongruentialGenerator.next(seed, yy);
            seed = LinearCongruentialGenerator.next(seed, zz);
            double offsetX = getFiddle(seed);
            double sqrX = Mth.square(quartXX + offsetX);
            if (biomeX != 0 && smallestDist < sqrX + maxQuartYY + maxQuartZZ) continue; //skip the rest of the loop
            seed = LinearCongruentialGenerator.next(seed, this.biomeZoomSeed);
            double offsetY = getFiddle(seed);
            double sqrY = Mth.square(quartYY + offsetY);
            if (biomeX != 0 && smallestDist < sqrX + sqrY + maxQuartZZ) continue; // skip the rest of the loop
            seed = LinearCongruentialGenerator.next(seed, this.biomeZoomSeed);
            double offsetZ = getFiddle(seed);
            double biomeDist = sqrX + sqrY + Mth.square(quartZZ + offsetZ);

            if (smallestDist > biomeDist) {
                smallestX = biomeX;
                smallestDist = biomeDist;
            }
        }
        return this.noiseBiomeSource.getNoiseBiome(
            (smallestX & 4) == 0 ? x : x + 1,
            (smallestX & 2) == 0 ? y : y + 1,
            (smallestX & 1) == 0 ? z : z + 1
        );
        // Leaf end - Carpet-Fixes - Optimized getBiome method
    }

    public Holder<Biome> getNoiseBiomeAtPosition(final double x, final double y, final double z) {
        int quartX = QuartPos.fromBlock(Mth.floor(x));
        int quartY = QuartPos.fromBlock(Mth.floor(y));
        int quartZ = QuartPos.fromBlock(Mth.floor(z));
        return this.getNoiseBiomeAtQuart(quartX, quartY, quartZ);
    }

    public Holder<Biome> getNoiseBiomeAtPosition(final BlockPos blockPos) {
        int quartX = QuartPos.fromBlock(blockPos.getX());
        int quartY = QuartPos.fromBlock(blockPos.getY());
        int quartZ = QuartPos.fromBlock(blockPos.getZ());
        return this.getNoiseBiomeAtQuart(quartX, quartY, quartZ);
    }

    public Holder<Biome> getNoiseBiomeAtQuart(final int quartX, final int quartY, final int quartZ) {
        return this.noiseBiomeSource.getNoiseBiome(quartX, quartY, quartZ);
    }

    private static double getFiddledDistance(
        final long seed, final int xRandom, final int yRandom, final int zRandom, final double distanceX, final double distanceY, final double distanceZ
    ) {
        long rval = seed;
        rval = LinearCongruentialGenerator.next(rval, xRandom);
        rval = LinearCongruentialGenerator.next(rval, yRandom);
        rval = LinearCongruentialGenerator.next(rval, zRandom);
        rval = LinearCongruentialGenerator.next(rval, xRandom);
        rval = LinearCongruentialGenerator.next(rval, yRandom);
        rval = LinearCongruentialGenerator.next(rval, zRandom);
        double fiddleX = getFiddle(rval);
        rval = LinearCongruentialGenerator.next(rval, seed);
        double fiddleY = getFiddle(rval);
        rval = LinearCongruentialGenerator.next(rval, seed);
        double fiddleZ = getFiddle(rval);
        return Mth.square(distanceZ + fiddleZ) + Mth.square(distanceY + fiddleY) + Mth.square(distanceX + fiddleX);
    }

    private static double getFiddle(final long rval) {
        return (double)(((rval >> 24) & (1024 - 1)) - (1024/2)) * (0.9 / 1024.0); // Paper - avoid floorMod, fp division, and fp subtraction
    }
}
