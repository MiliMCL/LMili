package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.AggregateProvider;

public record Average(@Override HolderSet<ContextFloatProvider> inputs) implements ContextFloatProvider, AggregateProvider<ContextFloatProvider> {
    public static final MapCodec<Average> MAP_CODEC = AggregateProvider.mapCodec(ContextFloatProviders.LIST_CODEC, Average::new);

    @Override
    public MapCodec<Average> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        float sum = 0.0F;
        int count = 0;

        for (Holder<ContextFloatProvider> input : this.inputs()) {
            sum += input.value().getFloatUnsafe(context);
            count++;
        }

        return sum / count;
    }
}
