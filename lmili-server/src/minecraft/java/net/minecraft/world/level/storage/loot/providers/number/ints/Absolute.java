package net.minecraft.world.level.storage.loot.providers.number.ints;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.UnaryProvider;

public record Absolute(@Override Holder<ContextIntProvider> input) implements ContextIntProvider, UnaryProvider<ContextIntProvider> {
    public static final MapCodec<Absolute> MAP_CODEC = UnaryProvider.codec(ContextIntProviders.CODEC, Absolute::new);

    @Override
    public MapCodec<Absolute> codec() {
        return MAP_CODEC;
    }

    @Override
    public int getIntUnsafe(final LootContext context) {
        return Math.absExact(this.input().value().getIntUnsafe(context));
    }
}
