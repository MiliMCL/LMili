package net.minecraft.world.level.storage.loot.providers.number.floats;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.providers.number.ConditionalProvider;

public record ConditionalValue(
    @Override Holder<LootItemCondition> condition, @Override Holder<ContextFloatProvider> onTrue, @Override Holder<ContextFloatProvider> onFalse
) implements ContextFloatProvider, ConditionalProvider<ContextFloatProvider> {
    public static final MapCodec<ConditionalValue> MAP_CODEC = ConditionalProvider.mapCodec(
        ContextFloatProviders.CODEC, ContextFloatProviders.exactly(0.0F), ConditionalValue::new
    );
    public static final Codec<ConditionalValue> CODEC = MAP_CODEC.codec();

    @Override
    public float getFloatUnsafe(final LootContext context) {
        return this.selectValue(context).value().getFloatUnsafe(context);
    }

    @Override
    public MapCodec<ConditionalValue> codec() {
        return MAP_CODEC;
    }
}
