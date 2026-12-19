package net.minecraft.advancements;

import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;

public record AdvancementHolder(Identifier id, Advancement value) {
    public static final StreamCodec<RegistryFriendlyByteBuf, AdvancementHolder> STREAM_CODEC = StreamCodec.composite(
        Identifier.STREAM_CODEC, AdvancementHolder::id, Advancement.STREAM_CODEC, AdvancementHolder::value, AdvancementHolder::new
    );

    public void register(final BootstrapContext<Advancement> output) {
        output.register(ResourceKey.create(Registries.ADVANCEMENT, this.id), this.value);
    }

    @Override
    public boolean equals(final Object obj) {
        return this == obj || obj instanceof AdvancementHolder holder && this.id.equals(holder.id);
    }

    @Override
    public int hashCode() {
        return this.id.hashCode();
    }

    @Override
    public String toString() {
        return this.id.toString();
    }

    // CraftBukkit start
    public final org.bukkit.advancement.Advancement toBukkit() {
        return new org.bukkit.craftbukkit.advancement.CraftAdvancement(this);
    }
    // CraftBukkit end
}
