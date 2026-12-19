package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.BinaryProvider;

public record Quotient(@Override Holder<ContextFloatProvider> left, @Override Holder<ContextFloatProvider> right)
    implements ContextFloatProvider,
    BinaryProvider<ContextFloatProvider> {
    public static final MapCodec<Quotient> MAP_CODEC = BinaryProvider.mapCodec(ContextFloatProviders.CODEC, Quotient::new);

    @Override
    public MapCodec<Quotient> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        return this.left().value().getFloatUnsafe(context) / this.right().value().getFloatUnsafe(context);
    }
}
