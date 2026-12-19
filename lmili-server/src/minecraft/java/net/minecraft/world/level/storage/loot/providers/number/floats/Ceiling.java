package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.UnaryProvider;

public record Ceiling(@Override Holder<ContextFloatProvider> input) implements ContextFloatProvider, UnaryProvider<ContextFloatProvider> {
    public static final MapCodec<Ceiling> MAP_CODEC = UnaryProvider.codec(ContextFloatProviders.CODEC, Ceiling::new);

    @Override
    public MapCodec<Ceiling> codec() {
        return MAP_CODEC;
    }

    @Override
    public float getFloatUnsafe(final LootContext context) {
        return Mth.ceil(this.input().value().getFloatUnsafe(context));
    }
}
