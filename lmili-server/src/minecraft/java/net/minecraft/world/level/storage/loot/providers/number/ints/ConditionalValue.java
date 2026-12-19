package net.minecraft.world.level.storage.loot.providers.number.ints;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.providers.number.ConditionalProvider;

public record ConditionalValue(
    @Override Holder<LootItemCondition> condition, @Override Holder<ContextIntProvider> onTrue, @Override Holder<ContextIntProvider> onFalse
) implements ContextIntProvider, ConditionalProvider<ContextIntProvider> {
    public static final MapCodec<ConditionalValue> MAP_CODEC = ConditionalProvider.mapCodec(
        ContextIntProviders.CODEC, ContextIntProviders.exactly(0), ConditionalValue::new
    );
    public static final Codec<ConditionalValue> CODEC = MAP_CODEC.codec();

    @Override
    public int getIntUnsafe(final LootContext context) {
        return this.selectValue(context).value().getIntUnsafe(context);
    }

    @Override
    public MapCodec<ConditionalValue> codec() {
        return MAP_CODEC;
    }
}
