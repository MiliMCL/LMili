package net.minecraft.world.level.levelgen;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.util.VisibleForDebug;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctionCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

public final class RandomState {
    private static final int MAX_BUFFER_POOLS = 16;
    private static final int MAX_BUFFER_AGE_TICKS = 20;
    private final long seed;
    private final PositionalRandomFactory random;
    private final HolderGetter<NormalNoise> noises;
    private final NoiseRouter router;
    private final MaterialSystem materialSystem;
    private final Map<ResourceKey<NormalNoise>, Noise> noiseInstances;
    private final Map<Identifier, PositionalRandomFactory> positionalRandoms;
    // Lmili start - Add secure seed V2 with Blake3
    private final PositionalRandomFactory aquiferRandom;
    private final PositionalRandomFactory oreRandom;
    // Lmili end
    private final DensityFunctionCompiler densityFunctionCompiler;
    private final ReentrantLock densityBufferPoolLock = new ReentrantLock();
    private final List<DensityBufferPool> densityBufferPools = new ArrayList<>(16);

    public static RandomState create(final HolderGetter<NormalNoise> noises, final long seed, final NoiseGeneratorSettings settings) {
        return create(noises, seed, settings.useLegacyRandomSource(), settings.defaultBlock(), settings.seaLevel(), settings.noiseRouter());
    }

    public static RandomState create(
        final HolderGetter<NormalNoise> noises,
        final long seed,
        final boolean useLegacyRandom,
        final BlockState defaultBlock,
        final int seaLevel,
        final NoiseRouter noiseRouter
    ) {
        return new RandomState(noises, seed, useLegacyRandom, defaultBlock, seaLevel, noiseRouter);
    }

    private RandomState(
        final HolderGetter<NormalNoise> noises,
        final long seed,
        final boolean useLegacyRandom,
        final BlockState defaultBlock,
        final int seaLevel,
        final NoiseRouter router
    ) {
        WorldgenRandom.Algorithm randomAlgorithm = useLegacyRandom ? WorldgenRandom.Algorithm.LEGACY : WorldgenRandom.Algorithm.XOROSHIRO;
        this.seed = seed;
        // Lmili start - Add secure seed V2 with Blake3
        final long[] secureWorldSeed = (fun.bm.mili.config.modules.function.SecureSeedConfig.enabled && fun.bm.mili.config.modules.function.SecureSeedConfig.version == 2)
            ? su.plo.matter.HashingV2.expandLevelSeedTo1024Bits(seed)
            : null;
        final long terrainSeed = (secureWorldSeed != null)
            ? su.plo.matter.HashingV2.getTerrainSeed(secureWorldSeed, su.plo.matter.HashingV2.TerrainType.BASE_TERRAIN)
            : seed;
        // Lmili end
        this.random = randomAlgorithm.newInstance(terrainSeed).forkPositional();
        this.noises = noises;
        this.router = router;
        this.noiseInstances = new ConcurrentHashMap<>();
        // Lmili start - Add secure seed V2 with Blake3
        this.aquiferRandom = secureWorldSeed != null
            ? randomAlgorithm.newInstance(su.plo.matter.HashingV2.getTerrainSeed(secureWorldSeed, su.plo.matter.HashingV2.TerrainType.AQUIFER)).forkPositional()
            : null;
        this.oreRandom = secureWorldSeed != null
            ? randomAlgorithm.newInstance(su.plo.matter.HashingV2.getTerrainSeed(secureWorldSeed, su.plo.matter.HashingV2.TerrainType.ORE)).forkPositional()
            : null;
        // Lmili end
        this.positionalRandoms = new ConcurrentHashMap<>();
        this.materialSystem = new MaterialSystem(this, defaultBlock, seaLevel, router.chunkSurfaceLevel(), this.random);
        this.densityFunctionCompiler = new DensityFunctionCompiler(
            new DensityFunction.CompileContext() {
                private RandomSource newLegacyInstance(final long seedOffset) {
                    // Lmili start - Add secure seed V2 with Blake3
                    if (secureWorldSeed != null) {
                        long climateSeed = su.plo.matter.HashingV2.getTerrainSeed(secureWorldSeed, su.plo.matter.HashingV2.TerrainType.CLIMATE);
                        return new su.plo.matter.WorldgenCryptoRandom(0, 0, su.plo.matter.Globals.Salt.UNDEFINED, climateSeed + seedOffset);
                    }
                    // Lmili end
                    return new LegacyRandomSource(seed + seedOffset);
                }

                @Override
                public Noise createNoiseSampler(final Holder<NormalNoise> parameters) {
                    if (parameters.is(Noises.TEMPERATURE_NETHER)) {
                        return parameters.value().createForLegacyNetherBiome(this.newLegacyInstance(0L));
                    } else {
                        return parameters.is(Noises.VEGETATION_NETHER)
                            ? parameters.value().createForLegacyNetherBiome(this.newLegacyInstance(1L))
                            : RandomState.this.getOrCreateNoise(parameters.unwrapKey().orElseThrow());
                    }
                }

                @Override
                public RandomSource createRandom(final Identifier seed) {
                    return useLegacyRandom && seed.equals(BlendedNoise.NOISE_SEED) ? this.newLegacyInstance(0L) : RandomState.this.random.fromHashOf(seed);
                }

                @Override
                public RandomSource createEndIslandRandom() {
                    // Lmili start - Add secure seed V2 with Blake3
                    if (secureWorldSeed != null) {
                        return new LegacyRandomSource(su.plo.matter.HashingV2.getTerrainSeed(secureWorldSeed, su.plo.matter.HashingV2.TerrainType.SURFACE));
                    }
                    // Lmili end
                    return new LegacyRandomSource(seed);
                }
            }
        );
    }

    public DensitySamplerSet samplersWithContext(final SamplerContext context) {
        return new DensitySamplerSet() {
            @Override
            public DensitySampler.Bound get(final DensityFunction function) {
                return RandomState.this.getSampler(function).bind(context);
            }

            @Override
            public float sampleValue(final DensityFunction function, final int blockX, final int blockY, final int blockZ) {
                return RandomState.this.getSampler(function).sampleValue(context, blockX, blockY, blockZ);
            }
        };
    }

    public Climate.Sampler createClimateSampler(final SamplerContext context) {
        return this.router.createClimateSampler(this.samplersWithContext(context));
    }

    public Noise getOrCreateNoise(final ResourceKey<NormalNoise> noise) {
        return this.noiseInstances.computeIfAbsent(noise, key -> Noises.instantiate(this.noises, this.random, noise));
    }

    public PositionalRandomFactory getOrCreateRandomFactory(final Identifier name) {
        // Lmili start - Add secure seed V2 with Blake3
        if (this.aquiferRandom != null && name.equals(Identifier.withDefaultNamespace("aquifer"))) {
            return this.aquiferRandom;
        }
        if (this.oreRandom != null && name.equals(Identifier.withDefaultNamespace("ore"))) {
            return this.oreRandom;
        }
        // Lmili end
        return this.positionalRandoms.computeIfAbsent(name, key -> this.random.fromHashOf(name).forkPositional());
    }

    public MaterialSystem surfaceSystem() {
        return this.materialSystem;
    }

    public DensitySampler getSampler(final DensityFunction function) {
        return this.densityFunctionCompiler.getSampler(function);
    }

    @VisibleForDebug
    public float sampleBlockValueUncached(final DensityFunction function, final int x, final int y, final int z) {
        return this.getSampler(function).sampleValue(SamplerContext.EMPTY_UNCACHED, x, y, z);
    }

    public DensityBufferPool acquireDensityBufferPool() {
        this.densityBufferPoolLock.lock();

        try {
            return this.densityBufferPools.isEmpty() ? new DensityBufferPool(20) : this.densityBufferPools.removeLast();
        } finally {
            this.densityBufferPoolLock.unlock();
        }
    }

    public void releaseDensityBufferPool(final DensityBufferPool pool) {
        this.densityBufferPoolLock.lock();

        try {
            if (this.densityBufferPools.size() < 16) {
                this.densityBufferPools.add(pool);
            }
        } finally {
            this.densityBufferPoolLock.unlock();
        }
    }

    public void garbageCollect() {
        this.densityBufferPoolLock.lock();

        try {
            this.densityBufferPools.removeIf(pool -> {
                pool.garbageCollect();
                return pool.isEmpty();
            });
        } finally {
            this.densityBufferPoolLock.unlock();
        }
    }

    @Deprecated
    public long seed() {
        return this.seed;
    }
}
