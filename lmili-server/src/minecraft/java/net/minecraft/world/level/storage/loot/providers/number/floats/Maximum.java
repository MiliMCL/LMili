package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.AggregateProvider;

public record Maximum(@Override HolderSet<ContextFloatProvider> inputs) implements ContextFloatProvider, AggregateProvider<ContextFloatProvider> {
    public static final MapCodec<Maximum> MAP_CODEC = AggregateProvider.mapCodec(ContextFloatProviders.LIST_CODEC, Maximum::new);

    @Override
    public MapCodec<Maximum> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        float value = -Float.MAX_VALUE;

        for (Holder<ContextFloatProvider> input : this.inputs()) {
            value = Math.max(value, input.value().getFloatUnsafe(context));
        }

        return value;
    }
}
