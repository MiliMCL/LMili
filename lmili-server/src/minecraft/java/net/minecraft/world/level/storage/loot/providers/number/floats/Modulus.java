package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.BinaryProvider;

public record Modulus(@Override Holder<ContextFloatProvider> left, @Override Holder<ContextFloatProvider> right)
    implements ContextFloatProvider,
    BinaryProvider<ContextFloatProvider> {
    public static final MapCodec<Modulus> MAP_CODEC = BinaryProvider.mapCodec(ContextFloatProviders.CODEC, Modulus::new);

    @Override
    public MapCodec<Modulus> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        float rightValue = this.right().value().getFloatUnsafe(context);
        return rightValue == 0.0F ? Float.NaN : this.left().value().getFloatUnsafe(context) % rightValue;
    }
}
