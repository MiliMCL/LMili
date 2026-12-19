package net.minecraft.world.level.storage.loot.providers.number.ints;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.BinaryProvider;

public record Modulus(@Override Holder<ContextIntProvider> left, @Override Holder<ContextIntProvider> right)
    implements ContextIntProvider,
    BinaryProvider<ContextIntProvider> {
    public static final MapCodec<Modulus> MAP_CODEC = BinaryProvider.mapCodec(ContextIntProviders.CODEC, Modulus::new);

    @Override
    public MapCodec<Modulus> codec() {
        return MAP_CODEC;
    }

    @Override
    public int getIntUnsafe(final LootContext context) throws ArithmeticException {
        return this.left().value().getIntUnsafe(context) % this.right().value().getIntUnsafe(context);
    }
}
