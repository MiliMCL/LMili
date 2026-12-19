package net.minecraft.world.level.storage.loot.providers.number.ints;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.RangeProvider;

public record UniformGenerator(@Override Holder<ContextIntProvider> min, @Override Holder<ContextIntProvider> max)
    implements ContextIntProvider,
    RangeProvider<ContextIntProvider> {
    public static final MapCodec<UniformGenerator> MAP_CODEC = RangeProvider.mapCodec(ContextIntProviders.CODEC, UniformGenerator::new);

    @Override
    public MapCodec<UniformGenerator> codec() {
        return MAP_CODEC;
    }

    @Override
    public int getIntUnsafe(final LootContext context) {
        return Mth.nextInt(context.getRandom(), this.min().value().getIntUnsafe(context), this.max().value().getIntUnsafe(context));
    }
}
