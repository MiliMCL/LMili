package net.minecraft.world.level.storage.loot.entries;

import com.mojang.datafixers.Products.P4;
import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder.Instance;
import com.mojang.serialization.codecs.RecordCodecBuilder.Mu;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.storage.loot.Validatable;
import net.minecraft.world.level.storage.loot.ValidationContext;
import net.minecraft.world.level.storage.loot.functions.FunctionUserBuilder;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.functions.LootItemFunctions;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

public abstract class UniformContainerBase extends LootPoolEntryContainer {
    public static final int DEFAULT_WEIGHT = 1;
    public static final int DEFAULT_QUALITY = 0;
    protected final int weight;
    protected final int quality;
    // Paper start - Configurable LootPool luck formula
    private Float lastLuck;
    private int lastWeight;
    // Paper end - Configurable LootPool luck formula

    protected UniformContainerBase(
        final int weight, final int quality, final Optional<Holder<LootItemCondition>> condition, final Optional<Holder<LootItemFunction>> modifier
    ) {
        super(condition, modifier);
        this.weight = weight;
        this.quality = quality;
    }

    @Override
    public abstract MapCodec<? extends UniformContainerBase> codec();

    protected static <T extends UniformContainerBase> P4<Mu<T>, Integer, Integer, Optional<Holder<LootItemCondition>>, Optional<Holder<LootItemFunction>>> uniformFields(
        final Instance<T> i
    ) {
        return i.group(Codec.INT.optionalFieldOf("weight", 1).forGetter(e -> e.weight), Codec.INT.optionalFieldOf("quality", 0).forGetter(e -> e.quality))
            .and(commonFields(i).t1())
            .and(LootItemFunctions.CODEC.optionalFieldOf("modifier").forGetter(e -> e.modifier));
    }

    @Override
    public void validate(final ValidationContext context) {
        super.validate(context);
        Validatable.validateHolder(context, "modifier", this.modifier);
    }

    public static UniformContainerBase.Builder<?> simpleBuilder(final UniformContainerBase.EntryConstructor constructor) {
        return new UniformContainerBase.DummyBuilder(constructor);
    }

    public abstract static class Builder<T extends UniformContainerBase.Builder<T>> extends LootPoolEntryContainer.Builder<T> implements FunctionUserBuilder<T> {
        protected int weight = 1;
        protected int quality = 0;

        public T setWeight(final int weight) {
            this.weight = weight;
            return this.getThis();
        }

        public T setQuality(final int quality) {
            this.quality = quality;
            return this.getThis();
        }
    }

    private static class DummyBuilder extends UniformContainerBase.Builder<UniformContainerBase.DummyBuilder> {
        private final UniformContainerBase.EntryConstructor constructor;

        public DummyBuilder(final UniformContainerBase.EntryConstructor constructor) {
            this.constructor = constructor;
        }

        @Override
        protected UniformContainerBase.DummyBuilder getThis() {
            return this;
        }

        @Override
        public LootPoolEntryContainer build() {
            return this.constructor.build(this.weight, this.quality, this.getCondition(), this.getModifier());
        }
    }

    protected abstract class EntryBase implements LootPoolEntry {
        @Override
        public int getWeight(final float luck) {
            // Paper start - Configurable LootPool luck formula
            // SEE: https://luckformula.emc.gs for details and data
            if (UniformContainerBase.this.lastLuck != null && UniformContainerBase.this.lastLuck == luck) {
                return lastWeight;
            }
            // This is vanilla
            float qualityModifer = (float) UniformContainerBase.this.quality * luck;
            double baseWeight = (UniformContainerBase.this.weight + qualityModifer);
            if (io.papermc.paper.configuration.GlobalConfiguration.get().misc.useAlternativeLuckFormula) {
                // Random boost to avoid losing precision in the final int cast on return
                final int weightBoost = 100;
                baseWeight *= weightBoost;
                // If we have vanilla 1, bump that down to 0 so nothing is is impacted
                // vanilla 3 = 300, 200 basis = impact 2%
                // =($B2*(($B2-100)/100/100))
                double impacted = baseWeight * ((baseWeight - weightBoost) / weightBoost / 100);
                // =($B$7/100)
                float luckModifier = Math.min(100, luck * 10) / 100;
                // =B2 - (C2 *($B$7/100))
                baseWeight = Math.ceil(baseWeight - (impacted * luckModifier));
            }
            UniformContainerBase.this.lastLuck = luck;
            UniformContainerBase.this.lastWeight = (int) Math.max(Math.floor(baseWeight), 0);
            return lastWeight;
            // Paper end - Configurable LootPool luck formula
        }
    }

    @FunctionalInterface
    public interface EntryConstructor {
        UniformContainerBase build(int weight, int quality, Optional<Holder<LootItemCondition>> condition, Optional<Holder<LootItemFunction>> modifier);
    }
}
