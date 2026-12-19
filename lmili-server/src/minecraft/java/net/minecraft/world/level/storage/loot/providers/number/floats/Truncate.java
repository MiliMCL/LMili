package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.UnaryProvider;

public record Truncate(@Override Holder<ContextFloatProvider> input) implements ContextFloatProvider, UnaryProvider<ContextFloatProvider> {
    public static final MapCodec<Truncate> MAP_CODEC = UnaryProvider.codec(ContextFloatProviders.CODEC, Truncate::new);

    @Override
    public MapCodec<Truncate> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        float value = this.input().value().getFloatUnsafe(context);
        return value > 0.0F ? (float)Math.floor(value) : (float)Math.ceil(value);
    }
}
