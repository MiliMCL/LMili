package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.MapCodec;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.providers.number.DispatcherProvider;

public record NumberDispatcher(@Override List<DispatcherProvider.Case<ContextFloatProvider>> cases, @Override Holder<ContextFloatProvider> defaultValue)
    implements ContextFloatProvider,
    DispatcherProvider<ContextFloatProvider> {
    public static final MapCodec<NumberDispatcher> MAP_CODEC = DispatcherProvider.mapCodec(
        ContextFloatProviders.CODEC, ContextFloatProviders.exactly(0.0F), NumberDispatcher::new
    );

    @Override
    public float getFloatUnsafe(final LootContext context) {
        return this.selectValue(context).value().getFloatUnsafe(context);
    }

    @Override
    public MapCodec<NumberDispatcher> codec() {
        return MAP_CODEC;
    }
}
