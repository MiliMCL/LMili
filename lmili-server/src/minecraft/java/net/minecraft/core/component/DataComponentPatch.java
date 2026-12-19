package net.minecraft.core.component;

import com.google.common.collect.Sets;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import it.unimi.dsi.fastutil.objects.ObjectIterable;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import java.util.Set;
import java.util.Map.Entry;
import java.util.function.Predicate;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

public final class DataComponentPatch {
    public static final DataComponentPatch EMPTY = new DataComponentPatch(Reference2ObjectMaps.emptyMap());
    public static final Codec<DataComponentPatch> CODEC = Codec.<DataComponentPatch.PatchKey, Object>dispatchedMap(DataComponentPatch.PatchKey.CODEC, DataComponentPatch.PatchKey::valueCodec)
        .xmap(data -> {
            if (data.isEmpty()) {
                return EMPTY;
            }

            Reference2ObjectMap<DataComponentType<?>, Object> map = new Reference2ObjectArrayMap<>(data.size());

            for (Entry<DataComponentPatch.PatchKey, ?> entry : data.entrySet()) {
                map.put(entry.getKey().type(), entry.getValue());
            }

            return new DataComponentPatch(map);
        }, patch -> {
            Reference2ObjectMap<DataComponentPatch.PatchKey, Object> map = new Reference2ObjectArrayMap<>(patch.map.size());

            for (Entry<DataComponentType<?>, Object> entry : Reference2ObjectMaps.fastIterable(patch.map)) {
                DataComponentType<?> type = entry.getKey();
                if (!type.isTransient()) {
                    Object value = entry.getValue();
                    map.put(new DataComponentPatch.PatchKey(type, Removed.isRemoved(value)), value);
                }
            }

            return map;
        });
    public static final StreamCodec<RegistryFriendlyByteBuf, DataComponentPatch> STREAM_CODEC = createStreamCodec(new DataComponentPatch.CodecGetter() {
        @Override
        public <T> StreamCodec<RegistryFriendlyByteBuf, T> apply(final DataComponentType<T> type) {
            return type.streamCodec().cast();
        }
    });
    public static final StreamCodec<RegistryFriendlyByteBuf, DataComponentPatch> DELIMITED_STREAM_CODEC = createStreamCodec(
        new DataComponentPatch.CodecGetter() {
            @Override
            public <T> StreamCodec<RegistryFriendlyByteBuf, T> apply(final DataComponentType<T> type) {
                StreamCodec<RegistryFriendlyByteBuf, T> original = type.streamCodec().cast();
                return original.apply(ByteBufCodecs.registryFriendlyLengthPrefixed(Integer.MAX_VALUE));
            }
        }
    );
    private static final String REMOVED_PREFIX = "!";
    public final Reference2ObjectMap<DataComponentType<?>, Object> map;

    private static StreamCodec<RegistryFriendlyByteBuf, DataComponentPatch> createStreamCodec(final DataComponentPatch.CodecGetter codecGetter) {
        return new StreamCodec<RegistryFriendlyByteBuf, DataComponentPatch>() {
            @Override
            public DataComponentPatch decode(final RegistryFriendlyByteBuf input) {
                int positiveCount = input.readVarInt();
                int negativeCount = input.readVarInt();
                if (positiveCount == 0 && negativeCount == 0) {
                    return DataComponentPatch.EMPTY;
                }

                int expectedSize = positiveCount + negativeCount;
                Reference2ObjectMap<DataComponentType<?>, Object> map = new Reference2ObjectArrayMap<>(Math.min(expectedSize, 65536));

                for (int i = 0; i < positiveCount; i++) {
                    DataComponentType<?> type = DataComponentType.STREAM_CODEC.decode(input);
                    Object value = codecGetter.apply(type).decode(input);
                    map.put(type, value);
                }

                for (int i = 0; i < negativeCount; i++) {
                    DataComponentType<?> type = DataComponentType.STREAM_CODEC.decode(input);
                    map.put(type, Removed.INSTANCE);
                }

                return new DataComponentPatch(map);
            }

            @Override
            public void encode(final RegistryFriendlyByteBuf output, final DataComponentPatch patch) {
                if (patch.isEmpty()) {
                    output.writeVarInt(0);
                    output.writeVarInt(0);
                } else {
                    ObjectIterable<it.unimi.dsi.fastutil.objects.Reference2ObjectMap.Entry<DataComponentType<?>, Object>> fastEntries = Reference2ObjectMaps.fastIterable(
                        patch.map
                    );
                    // Paper start - data sanitization for items
                    final io.papermc.paper.util.sanitizer.ItemObfuscationSession itemObfuscationSession = patch.map.isEmpty()
                        ? null // Avoid thread local lookup of current session if it won't be needed anyway.
                        : io.papermc.paper.util.sanitizer.ItemObfuscationSession.currentSession();
                    // Paper end - data sanitization for items
                    int positiveCount = 0;
                    int negativeCount = 0;

                    for (it.unimi.dsi.fastutil.objects.Reference2ObjectMap.Entry<DataComponentType<?>, Object> entry : fastEntries) {
                        if (Removed.isNotRemoved(entry.getValue())) {
                            if (!io.papermc.paper.util.sanitizer.ItemComponentSanitizer.shouldDrop(itemObfuscationSession, entry.getKey())) positiveCount++; // Paper - data sanitization for items
                        } else {
                            negativeCount++;
                        }
                    }

                    output.writeVarInt(positiveCount);
                    output.writeVarInt(negativeCount);

                    for (it.unimi.dsi.fastutil.objects.Reference2ObjectMap.Entry<DataComponentType<?>, Object> entry : fastEntries) {
                        Object value = entry.getValue();
                        value = io.papermc.paper.util.sanitizer.ItemComponentSanitizer.override(itemObfuscationSession, entry.getKey(), value); // Paper - data sanitization for items
                        if (Removed.isNotRemoved(value)) {
                            DataComponentType<?> type = entry.getKey();
                            DataComponentType.STREAM_CODEC.encode(output, type);
                            this.encodeComponent(output, type, value);
                        }
                    }

                    for (it.unimi.dsi.fastutil.objects.Reference2ObjectMap.Entry<DataComponentType<?>, Object> entry : fastEntries) {
                        if (Removed.isRemoved(entry.getValue())) {
                            DataComponentType<?> type = entry.getKey();
                            DataComponentType.STREAM_CODEC.encode(output, type);
                        }
                    }
                }
            }

            private <T> void encodeComponent(final RegistryFriendlyByteBuf output, final DataComponentType<T> type, final Object value) {
                // Paper start - codec errors of random anonymous classes are useless
                try {
                    codecGetter.apply(type).encode(output, (T)value);
                } catch (final Exception e) {
                    throw new RuntimeException("Error encoding component " + type, e);
                }
                // Paper end - codec errors of random anonymous classes are useless
            }
        };
    }

    DataComponentPatch(final Reference2ObjectMap<DataComponentType<?>, Object> map) {
        this.map = map;
    }

    public static DataComponentPatch.Builder builder() {
        return new DataComponentPatch.Builder();
    }

    public <T> @Nullable T get(final DataComponentGetter prototype, final DataComponentType<? extends T> type) {
        return getFromPatchAndPrototype(this.map, prototype, type);
    }

    static <T> T getFromPatchAndPrototype(
        final Reference2ObjectMap<DataComponentType<?>, Object> patch, final DataComponentGetter prototype, final DataComponentType<? extends T> type
    ) {
        Object value = patch.get(type);
        return (T)(value != null ? Removed.removedToNull(value) : prototype.get(type));
    }

    public int size() {
        return this.map.size();
    }

    public DataComponentPatch forget(final Predicate<DataComponentType<?>> test) {
        if (this.isEmpty()) {
            return EMPTY;
        }

        Reference2ObjectMap<DataComponentType<?>, Object> newMap = new Reference2ObjectArrayMap<>(this.map);
        newMap.keySet().removeIf(test);
        return newMap.isEmpty() ? EMPTY : new DataComponentPatch(newMap);
    }

    public boolean isEmpty() {
        return this.map.isEmpty();
    }

    public DataComponentPatch.SplitResult split() {
        if (this.isEmpty()) {
            return DataComponentPatch.SplitResult.EMPTY;
        }

        DataComponentMap.Builder added = DataComponentMap.builder();
        Set<DataComponentType<?>> removed = Sets.newIdentityHashSet();
        this.map.forEach((type, value) -> {
            if (Removed.isNotRemoved(value)) {
                added.setUnchecked((DataComponentType<?>)type, value);
            } else {
                removed.add((DataComponentType<?>)type);
            }
        });
        return new DataComponentPatch.SplitResult(added.build(), removed);
    }

    @Override
    public boolean equals(final Object obj) {
        return this == obj || obj instanceof DataComponentPatch patch && this.map.equals(patch.map);
    }

    @Override
    public int hashCode() {
        return this.map.hashCode();
    }

    @Override
    public String toString() {
        return toString(this.map);
    }

    static String toString(final Reference2ObjectMap<DataComponentType<?>, Object> map) {
        StringBuilder builder = new StringBuilder();
        builder.append('{');
        boolean first = true;

        for (Entry<DataComponentType<?>, Object> entry : Reference2ObjectMaps.fastIterable(map)) {
            if (first) {
                first = false;
            } else {
                builder.append(", ");
            }

            Object value = entry.getValue();
            if (Removed.isNotRemoved(value)) {
                builder.append(entry.getKey());
                builder.append("=>");
                builder.append(value);
            } else {
                builder.append("!");
                builder.append(entry.getKey());
            }
        }

        builder.append('}');
        return builder.toString();
    }

    public static class Builder {
        private final Reference2ObjectMap<DataComponentType<?>, Object> map = new Reference2ObjectArrayMap<>();

        private Builder() {
        }

        // CraftBukkit start
        public void copy(DataComponentPatch orig) {
            this.map.putAll(orig.map);
        }

        public void clear(DataComponentType<?> type) {
            this.map.remove(type);
        }

        public boolean isSet(DataComponentType<?> type) {
            return this.map.containsKey(type);
        }

        public boolean isEmpty() {
            return this.map.isEmpty();
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }

            if (object instanceof DataComponentPatch.Builder patch) {
                return this.map.equals(patch.map);
            }

            return false;
        }

        @Override
        public int hashCode() {
            return this.map.hashCode();
        }
        // CraftBukkit end

        public <T> DataComponentPatch.Builder set(final DataComponentType<T> type, final T value) {
            this.map.put(type, value);
            return this;
        }

        public <T> DataComponentPatch.Builder remove(final DataComponentType<T> type) {
            this.map.put(type, Removed.INSTANCE);
            return this;
        }

        public <T> DataComponentPatch.Builder set(final TypedDataComponent<T> component) {
            return this.set(component.type(), component.value());
        }

        public <T> DataComponentPatch.Builder set(final Iterable<TypedDataComponent<?>> components) {
            for (TypedDataComponent<?> component : components) {
                this.set(component);
            }

            return this;
        }

        public DataComponentPatch build() {
            return this.map.isEmpty() ? DataComponentPatch.EMPTY : new DataComponentPatch(this.map);
        }
    }

    @FunctionalInterface
    private interface CodecGetter {
        <T> StreamCodec<? super RegistryFriendlyByteBuf, T> apply(DataComponentType<T> type);
    }

    private record PatchKey(DataComponentType<?> type, boolean removed) {
        public static final Codec<DataComponentPatch.PatchKey> CODEC = Codec.STRING
            .flatXmap(
                string -> {
                    boolean removed = string.startsWith("!");
                    if (removed) {
                        string = string.substring("!".length());
                    }

                    Identifier id = Identifier.tryParse(string);
                    DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.getValue(id);
                    if (type == null) {
                        return DataResult.error(() -> "No component with type: '" + id + "'");
                    } else {
                        return type.isTransient()
                            ? DataResult.error(() -> "'" + id + "' is not a persistent component")
                            : DataResult.success(new DataComponentPatch.PatchKey(type, removed));
                    }
                },
                key -> {
                    DataComponentType<?> type = key.type();
                    Identifier id = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type);
                    return id == null
                        ? DataResult.error(() -> "Unregistered component: " + type)
                        : DataResult.success(key.removed() ? "!" + id : id.toString());
                }
            );

        public Codec<?> valueCodec() {
            return this.removed ? Removed.CODEC : this.type.codecOrThrow();
        }
    }

    public record SplitResult(DataComponentMap added, Set<DataComponentType<?>> removed) {
        public static final DataComponentPatch.SplitResult EMPTY = new DataComponentPatch.SplitResult(DataComponentMap.EMPTY, Set.of());
    }
}
