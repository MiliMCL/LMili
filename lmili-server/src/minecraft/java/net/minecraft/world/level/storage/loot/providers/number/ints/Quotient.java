package net.minecraft.world.level.storage.loot.providers.number.ints;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.BinaryProvider;

public record Quotient(@Override Holder<ContextIntProvider> left, @Override Holder<ContextIntProvider> right)
    implements ContextIntProvider,
    BinaryProvider<ContextIntProvider> {
    public static final MapCodec<Quotient> MAP_CODEC = BinaryProvider.mapCodec(ContextIntProviders.CODEC, Quotient::new);

    @Override
    public MapCodec<Quotient> codec() {
        return MAP_CODEC;
    }

    @Override
    public int getIntUnsafe(final LootContext context) throws ArithmeticException {
        return this.left().value().getIntUnsafe(context) / this.right().value().getIntUnsafe(context);
    }
}
