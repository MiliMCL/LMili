package net.minecraft.advancements.triggers;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Optional;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.advancements.predicates.StatePropertiesPredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.codec.RegistryCodecs;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

public class BeeNestDestroyedTrigger extends SimpleCriterionTrigger<BeeNestDestroyedTrigger.TriggerInstance> {
    @Override
    public Codec<BeeNestDestroyedTrigger.TriggerInstance> codec() {
        return BeeNestDestroyedTrigger.TriggerInstance.CODEC;
    }

    public void trigger(final ServerPlayer player, final BlockState state, final ItemStack itemStack, final int numBeesInside) {
        this.trigger(player, t -> t.matches(state, itemStack, numBeesInside));
    }

    public record TriggerInstance(
        @Override Optional<Holder<LootItemCondition>> player,
        Optional<HolderSet<Block>> block,
        Optional<StatePropertiesPredicate> state,
        Optional<ItemPredicate> item,
        MinMaxBounds.Ints beesInside
    ) implements SimpleCriterionTrigger.SimpleInstance {
        public static final Codec<BeeNestDestroyedTrigger.TriggerInstance> CODEC = RecordCodecBuilder.create(
            i -> i.group(
                    LootItemCondition.CODEC.optionalFieldOf("player").forGetter(BeeNestDestroyedTrigger.TriggerInstance::player),
                    RegistryCodecs.holderSet(Registries.BLOCK).optionalFieldOf("blocks").forGetter(BeeNestDestroyedTrigger.TriggerInstance::block),
                    StatePropertiesPredicate.CODEC.optionalFieldOf("state").forGetter(BeeNestDestroyedTrigger.TriggerInstance::state),
                    ItemPredicate.CODEC.optionalFieldOf("item").forGetter(BeeNestDestroyedTrigger.TriggerInstance::item),
                    MinMaxBounds.Ints.CODEC
                        .optionalFieldOf("num_bees_inside", MinMaxBounds.Ints.ANY)
                        .forGetter(BeeNestDestroyedTrigger.TriggerInstance::beesInside)
                )
                .apply(i, BeeNestDestroyedTrigger.TriggerInstance::new)
        );

        public static Criterion<BeeNestDestroyedTrigger.TriggerInstance> destroyedBeeNest(
            final HolderGetter<Block> blocks, final Block block, final ItemPredicate.Builder itemPredicate, final MinMaxBounds.Ints numBeesInside
        ) {
            return destroyedBeeNest(HolderSet.direct(block.builtInRegistryHolder()), itemPredicate, numBeesInside);
        }

        public static Criterion<BeeNestDestroyedTrigger.TriggerInstance> destroyedBeeNest(
            final HolderSet<Block> block, final ItemPredicate.Builder itemPredicate, final MinMaxBounds.Ints numBeesInside
        ) {
            return CriteriaTriggers.BEE_NEST_DESTROYED
                .createCriterion(
                    new BeeNestDestroyedTrigger.TriggerInstance(
                        Optional.empty(), Optional.of(block), Optional.empty(), Optional.of(itemPredicate.build()), numBeesInside
                    )
                );
        }

        public boolean matches(final BlockState state, final ItemStack itemStack, final int numBeesInside) {
            return (!this.block.isPresent() || state.is(this.block.get()))
                && (!this.state.isPresent() || this.state.get().matches(state))
                && (!this.item.isPresent() || this.item.get().test(itemStack))
                && this.beesInside.matches(numBeesInside);
        }
    }
}
