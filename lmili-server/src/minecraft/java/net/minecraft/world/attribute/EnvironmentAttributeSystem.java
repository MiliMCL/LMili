package net.minecraft.world.attribute;

import com.google.common.annotations.VisibleForTesting;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.Mth;
import net.minecraft.world.clock.ClockManager;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.timeline.Timeline;
import org.jspecify.annotations.Nullable;

public class EnvironmentAttributeSystem implements EnvironmentAttributeReader {
    private final Map<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> attributeSamplers = new Reference2ObjectOpenHashMap<>();

    private EnvironmentAttributeSystem(final Map<EnvironmentAttribute<?>, List<EnvironmentAttributeLayer<?>>> layersByAttribute) {
        layersByAttribute.forEach(
            (attribute, layers) -> this.attributeSamplers
                .put(
                    (EnvironmentAttribute<?>)attribute,
                    this.bakeLayerSampler((EnvironmentAttribute<?>)attribute, (List<? extends EnvironmentAttributeLayer<?>>)layers)
                )
        );
    }

    private <Value> EnvironmentAttributeSystem.ValueSampler<Value> bakeLayerSampler(
        final EnvironmentAttribute<Value> attribute, final List<? extends EnvironmentAttributeLayer<?>> untypedLayers
    ) {
        List<EnvironmentAttributeLayer<Value>> layers = new ArrayList<>((Collection<? extends EnvironmentAttributeLayer<Value>>)untypedLayers);
        Value constantBaseValue = attribute.defaultValue();

        while (!layers.isEmpty()) {
            if (!(layers.getFirst() instanceof EnvironmentAttributeLayer.Constant<Value> constantLayer)) {
                break;
            }

            constantBaseValue = constantLayer.applyConstant(constantBaseValue);
            layers.removeFirst();
        }

        boolean isAffectedByPosition = layers.stream().anyMatch(layer -> layer instanceof EnvironmentAttributeLayer.Positional);
        return new EnvironmentAttributeSystem.ValueSampler<>(attribute, constantBaseValue, List.copyOf(layers), isAffectedByPosition);
    }

    public static EnvironmentAttributeSystem.Builder builder() {
        return new EnvironmentAttributeSystem.Builder();
    }

    private static void addStaticLayers(final EnvironmentAttributeSystem.Builder builder, final LevelAccessor level) {
        RegistryAccess registries = level.registryAccess();
        BiomeManager biomeManager = level.getBiomeManager();
        addDimensionLayer(builder, level.dimensionType());
        addBiomeLayer(builder, registries.lookupOrThrow(Registries.BIOME), biomeManager);
    }

    private static void addDynamicLayers(final EnvironmentAttributeSystem.Builder builder, final Level level) {
        ClockManager clockManager = level.clockManager();
        level.dimensionType().timelines().forEach(timeline -> builder.addTimelineLayer((Holder<Timeline>)timeline, clockManager));
        if (level.canHaveWeather()) {
            WeatherAttributes.addBuiltinLayers(builder, WeatherAttributes.WeatherAccess.from(level));
        }
    }

    private static void addDimensionLayer(final EnvironmentAttributeSystem.Builder builder, final DimensionType dimensionType) {
        builder.addConstantLayer(dimensionType.attributes());
    }

    private static void addBiomeLayer(final EnvironmentAttributeSystem.Builder builder, final HolderLookup<Biome> biomes, final BiomeManager biomeManager) {
        Stream<EnvironmentAttribute<?>> attributesProvidedByBiomes = biomes.listElements()
            .flatMap(biome -> biome.value().getAttributes().keySet().stream())
            .distinct();
        attributesProvidedByBiomes.forEach(attribute -> addBiomeLayerForAttribute(builder, (EnvironmentAttribute<?>)attribute, biomeManager));
    }

    private static <Value> void addBiomeLayerForAttribute(
        final EnvironmentAttributeSystem.Builder builder, final EnvironmentAttribute<Value> attribute, final BiomeManager biomeManager
    ) {
        builder.addPositionalLayer(
            attribute,
            (baseValue, pos, biomeWeights) -> {
                if (biomeWeights != null && attribute.isSpatiallyInterpolated()) {
                    return biomeWeights.applyAttributeLayer(attribute, baseValue);
                }

                Holder<Biome> biome = attribute.isFullResolutionBiomes()
                    ? biomeManager.getBiome(Mth.floor(pos.x), Mth.floor(pos.y), Mth.floor(pos.z))
                    : biomeManager.getNoiseBiomeAtPosition(pos.x, pos.y, pos.z);
                return biome.value().getAttributes().applyModifier(attribute, baseValue);
            }
        );
    }

    // Folia start - region threading
    // we need to copy the samplers so that the tick caching is not subject to race conditions
    // global region is here, per region is in RegionizedWorldData
    private volatile Reference2ObjectOpenHashMap<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> global;

    private Reference2ObjectOpenHashMap<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> getSamplers() {
        io.papermc.paper.threadedregions.RegionizedWorldData worldData = io.papermc.paper.threadedregions.TickRegionScheduler.getCurrentRegionizedWorldData();
        if (worldData == null || worldData.world.environmentAttributes() != this) {
            if (this.global == null) {
                synchronized (this) {
                    if (this.global == null) {
                        this.global = this.cloneSamplers();
                    }
                }
            }
            return this.global;
        }

        if (worldData.attributeSamplers == null) {
            worldData.attributeSamplers = this.cloneSamplers();
        }
        return worldData.attributeSamplers;
    }

    private Reference2ObjectOpenHashMap<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> cloneSamplers() {
        final Reference2ObjectOpenHashMap<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> ret = new Reference2ObjectOpenHashMap<>(this.attributeSamplers.size());

        for (final Map.Entry<EnvironmentAttribute<?>, EnvironmentAttributeSystem.ValueSampler<?>> entry : this.attributeSamplers.entrySet()) {
            ret.put(entry.getKey(), entry.getValue().copy());
        }

        return ret;
    }
    // Folia end - region threading

    public void invalidateTickCache() {
        this.getSamplers().values().forEach(EnvironmentAttributeSystem.ValueSampler::invalidateTickCache); // Folia - region threading
    }

    private <Value> EnvironmentAttributeSystem.@Nullable ValueSampler<Value> getValueSampler(final EnvironmentAttribute<Value> attribute) {
        return (EnvironmentAttributeSystem.ValueSampler<Value>)this.getSamplers().get(attribute); // Folia - region threading
    }

    @Override
    public <Value> Value getDimensionValue(final EnvironmentAttribute<Value> attribute) {
        if (SharedConstants.IS_RUNNING_IN_IDE && attribute.isPositional()) {
            throw new IllegalStateException("Position must always be provided for positional attribute " + attribute);
        }

        EnvironmentAttributeSystem.ValueSampler<Value> sampler = this.getValueSampler(attribute);
        return sampler == null ? attribute.defaultValue() : sampler.getDimensionValue();
    }

    @Override
    public <Value> Value getValue(final EnvironmentAttribute<Value> attribute, final Vec3 pos, final @Nullable SpatialAttributeInterpolator biomeInterpolator) {
        EnvironmentAttributeSystem.ValueSampler<Value> sampler = this.getValueSampler(attribute);
        return sampler == null ? attribute.defaultValue() : sampler.getValue(pos, biomeInterpolator);
    }

    @VisibleForTesting
    <Value> Value getConstantBaseValue(final EnvironmentAttribute<Value> attribute) {
        EnvironmentAttributeSystem.ValueSampler<Value> sampler = this.getValueSampler(attribute);
        return sampler != null ? sampler.baseValue : attribute.defaultValue();
    }

    @VisibleForTesting
    boolean isAffectedByPosition(final EnvironmentAttribute<?> attribute) {
        EnvironmentAttributeSystem.ValueSampler<?> sampler = this.getValueSampler(attribute);
        return sampler != null && sampler.isAffectedByPosition;
    }

    public static class Builder {
        private final Map<EnvironmentAttribute<?>, List<EnvironmentAttributeLayer<?>>> layersByAttribute = new HashMap<>();

        private Builder() {
        }

        public EnvironmentAttributeSystem.Builder addDefaultLayers(final Level level) {
            this.addStaticLayers(level);
            this.addDynamicLayers(level);
            return this;
        }

        public EnvironmentAttributeSystem.Builder addStaticLayers(final LevelAccessor level) {
            EnvironmentAttributeSystem.addStaticLayers(this, level);
            return this;
        }

        public EnvironmentAttributeSystem.Builder addDynamicLayers(final Level level) {
            EnvironmentAttributeSystem.addDynamicLayers(this, level);
            return this;
        }

        public EnvironmentAttributeSystem.Builder addConstantLayer(final EnvironmentAttributeMap attributeMap) {
            for (EnvironmentAttribute<?> attribute : attributeMap.keySet()) {
                this.addConstantEntry(attribute, attributeMap);
            }

            return this;
        }

        private <Value> EnvironmentAttributeSystem.Builder addConstantEntry(
            final EnvironmentAttribute<Value> attribute, final EnvironmentAttributeMap attributeMap
        ) {
            EnvironmentAttributeMap.Entry<Value, ?> entry = attributeMap.get(attribute);
            if (entry == null) {
                throw new IllegalArgumentException("Missing attribute " + attribute);
            } else {
                return this.addConstantLayer(attribute, entry::applyModifier);
            }
        }

        public <Value> EnvironmentAttributeSystem.Builder addConstantLayer(
            final EnvironmentAttribute<Value> attribute, final EnvironmentAttributeLayer.Constant<Value> layer
        ) {
            return this.addLayer(attribute, layer);
        }

        public <Value> EnvironmentAttributeSystem.Builder addTimeBasedLayer(
            final EnvironmentAttribute<Value> attribute, final EnvironmentAttributeLayer.TimeBased<Value> layer
        ) {
            return this.addLayer(attribute, layer);
        }

        public <Value> EnvironmentAttributeSystem.Builder addPositionalLayer(
            final EnvironmentAttribute<Value> attribute, final EnvironmentAttributeLayer.Positional<Value> layer
        ) {
            return this.addLayer(attribute, layer);
        }

        private <Value> EnvironmentAttributeSystem.Builder addLayer(final EnvironmentAttribute<Value> attribute, final EnvironmentAttributeLayer<Value> layer) {
            this.layersByAttribute.computeIfAbsent(attribute, t -> new ArrayList<>()).add(layer);
            return this;
        }

        public EnvironmentAttributeSystem.Builder addTimelineLayer(final Holder<Timeline> timeline, final ClockManager clockManager) {
            for (EnvironmentAttribute<?> attribute : timeline.value().attributes()) {
                this.addTimelineLayerForAttribute(timeline, attribute, clockManager);
            }

            return this;
        }

        private <Value> void addTimelineLayerForAttribute(
            final Holder<Timeline> timeline, final EnvironmentAttribute<Value> attribute, final ClockManager clockManager
        ) {
            this.addTimeBasedLayer(attribute, timeline.value().createTrackSampler(attribute, clockManager));
        }

        public EnvironmentAttributeSystem build() {
            return new EnvironmentAttributeSystem(this.layersByAttribute);
        }
    }

    public static class ValueSampler<Value> { // Folia - public
        private final EnvironmentAttribute<Value> attribute;
        private final Value baseValue;
        private final List<EnvironmentAttributeLayer<Value>> layers;
        private final boolean isAffectedByPosition;
        private @Nullable Value cachedTickValue;
        // Mili: volatile -- invalidateTickCache bumps this on the tick
        // thread (incl. mid-tick clock/weather changes) while slice workers
        // read it to validate their ThreadLocal positional entries below;
        // without volatile a worker could keep matching stale entries.
        private volatile int cacheTickId;

        // Folia start - region threading
        public ValueSampler<Value> copy() {
            final List<EnvironmentAttributeLayer<Value>> newLayers = new ArrayList<>(this.layers.size());
            for (final EnvironmentAttributeLayer<Value> layer : this.layers) {
                newLayers.add(layer.copy());
            }

            return new ValueSampler<>(this.attribute, this.baseValue, newLayers, this.isAffectedByPosition);
        }
        // Folia end - region threading

        private ValueSampler(
            final EnvironmentAttribute<Value> attribute,
            final Value baseValue,
            final List<EnvironmentAttributeLayer<Value>> layers,
            final boolean isAffectedByPosition
        ) {
            this.attribute = attribute;
            this.baseValue = baseValue;
            this.layers = layers;
            this.isAffectedByPosition = isAffectedByPosition;
        }

        public void invalidateTickCache() {
            this.cachedTickValue = null;
            this.cacheTickId++;
        }

        public Value getDimensionValue() {
            if (this.cachedTickValue != null) {
                return this.cachedTickValue;
            }

            Value result = this.computeValueNotPositional();
            this.cachedTickValue = result;
            return result;
        }

        // Mili start - perf(P0): tick-scoped positional memoization.
        // Spawn checks query the same block position repeatedly within one
        // tick (per category / per attempt); positional layers are pure
        // functions of (pos, tick) when no interpolator is involved, so a
        // ThreadLocal direct-mapped cache keyed by block pos + cacheTickId
        // is exact within the tick and race-free across slice workers
        // (samplers themselves are shared per-region). Time/weather layers
        // still invalidate via cacheTickId (invalidateTickCache per tick).
        // Mid-tick invalidation (clock set / weather change calling
        // invalidateTickCache during a tick) bumps cacheTickId, so entries
        // stamped with the old id stop matching on each thread's next query;
        // other threads' ThreadLocal entries are not proactively cleared
        // (impossible), they just become unreachable. A query already in
        // flight when the bump lands may still return the pre-change value
        // once -- same semantics as the cachedTickValue dimension cache.
        // Memory bound: per thread per sampler copy, 512 slots of
        // long+int+ref (~10 KiB); sampler copies exist per attribute per
        // region (plus one global set), and only attributes actually
        // queried positionally on a thread allocate theirs.
        private static final int POS_CACHE_SIZE = 512;
        private final ThreadLocal<long[]> posCacheKeys = ThreadLocal.withInitial(() -> new long[POS_CACHE_SIZE]);
        private final ThreadLocal<Object[]> posCacheValues = ThreadLocal.withInitial(() -> new Object[POS_CACHE_SIZE]);
        private final ThreadLocal<int[]> posCacheTicks = ThreadLocal.withInitial(() -> new int[POS_CACHE_SIZE]);

        public Value getValue(final Vec3 pos, final @Nullable SpatialAttributeInterpolator biomeInterpolator) {
            if (!this.isAffectedByPosition) {
                return this.getDimensionValue();
            }
            if (biomeInterpolator != null || this.attribute.isSpatiallyInterpolated()) {
                return this.computeValuePositional(pos, biomeInterpolator);
            }
            final int bx = Mth.floor(pos.x), by = Mth.floor(pos.y), bz = Mth.floor(pos.z);
            // Mili: the packed key is 26+26+12 bits; outside these ranges
            // it would wrap and alias another position's entry, so bypass
            // the cache instead of caching under a wrapped key.
            if (bx < -(1 << 25) || bx >= (1 << 25)
                    || bz < -(1 << 25) || bz >= (1 << 25)
                    || by < -(1 << 11) || by >= (1 << 11)) {
                return this.computeValuePositional(pos, null);
            }
            final long key = ((long) (bx & 0x3FFFFFF) << 38) | ((long) (bz & 0x3FFFFFF) << 12) | (by & 0xFFF);
            final int slot = (int) ((key ^ (key >>> 33)) & (POS_CACHE_SIZE - 1));
            final long[] keys = this.posCacheKeys.get();
            final int[] ticks = this.posCacheTicks.get();
            if (ticks[slot] == this.cacheTickId && keys[slot] == key) {
                @SuppressWarnings("unchecked") final Value cached = (Value) this.posCacheValues.get()[slot];
                if (cached != null) {
                    return cached;
                }
            }
            final Value result = this.computeValuePositional(pos, null);
            keys[slot] = key;
            ticks[slot] = this.cacheTickId;
            this.posCacheValues.get()[slot] = result;
            return result;
        }
        // Mili end

        private Value computeValuePositional(final Vec3 pos, final @Nullable SpatialAttributeInterpolator biomeInterpolator) {
            Value result = this.baseValue;

            for (EnvironmentAttributeLayer<Value> layer : this.layers) {
                result = (Value)(switch (layer) {
                    case EnvironmentAttributeLayer.Constant<Value> constantLayer -> constantLayer.applyConstant(result);
                    case EnvironmentAttributeLayer.TimeBased<Value> timeBasedLayer -> timeBasedLayer.applyTimeBased(result, this.cacheTickId);
                    case EnvironmentAttributeLayer.Positional<Value> positionalLayer -> positionalLayer.applyPositional(
                        result, Objects.requireNonNull(pos), biomeInterpolator
                    );
                    default -> throw new MatchException(null, null);
                });
            }

            return this.attribute.sanitizeValue(result);
        }

        private Value computeValueNotPositional() {
            Value result = this.baseValue;

            for (EnvironmentAttributeLayer<Value> layer : this.layers) {
                result = (Value)(switch (layer) {
                    case EnvironmentAttributeLayer.Constant<Value> constantLayer -> constantLayer.applyConstant(result);
                    case EnvironmentAttributeLayer.TimeBased<Value> timeBasedLayer -> timeBasedLayer.applyTimeBased(result, this.cacheTickId);
                    case EnvironmentAttributeLayer.Positional<Value> ignored -> result;
                    default -> throw new MatchException(null, null);
                });
            }

            return this.attribute.sanitizeValue(result);
        }
    }
}
