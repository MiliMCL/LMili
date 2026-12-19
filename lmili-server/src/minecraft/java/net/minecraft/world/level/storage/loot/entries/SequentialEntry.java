package net.minecraft.world.level.storage.loot.entries;

import com.mojang.serialization.MapCodec;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

public class SequentialEntry extends CompositeEntryBase {
    public static final MapCodec<SequentialEntry> MAP_CODEC = createCodec(SequentialEntry::new);

    public SequentialEntry(
        final List<LootPoolEntryContainer> children, final Optional<Holder<LootItemCondition>> condition, final Optional<Holder<LootItemFunction>> modifier
    ) {
        super(children, condition, modifier);
    }

    @Override
    public MapCodec<SequentialEntry> codec() {
        return MAP_CODEC;
    }

    @Override
    protected ComposableEntryContainer compose(final List<? extends ComposableEntryContainer> entries) {
        return switch (entries.size()) {
            case 0 -> ALWAYS_TRUE;
            case 1 -> (ComposableEntryContainer)entries.get(0);
            case 2 -> entries.get(0).and(entries.get(1));
            default -> (context, output) -> {
                for (ComposableEntryContainer entry : entries) {
                    if (!entry.expand(context, output)) {
                        return false;
                    }
                }

                return true;
            };
        };
    }

    public static SequentialEntry.Builder sequential(final LootPoolEntryContainer.Builder<?>... entries) {
        return new SequentialEntry.Builder(entries);
    }

    public static class Builder extends CompositeEntryBase.Builder<SequentialEntry, SequentialEntry.Builder> {
        public Builder(final LootPoolEntryContainer.Builder<?>... entries) {
            super(entries);
        }

        @Override
        protected SequentialEntry.Builder getThis() {
            return this;
        }

        @Override
        public SequentialEntry.Builder then(final LootPoolEntryContainer.Builder<?> other) {
            this.addEntry(other);
            return this;
        }

        @Override
        public LootPoolEntryContainer build() {
            return this.build(SequentialEntry::new);
        }
    }
}
