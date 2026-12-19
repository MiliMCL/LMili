package net.minecraft.core.component;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import org.jspecify.annotations.Nullable;

public final class Removed {
    public static final Removed INSTANCE = new Removed();
    public static final Codec<Removed> CODEC = MapCodec.unitCodec(INSTANCE);

    private Removed() {
    }

    @Override
    public String toString() {
        return "<removed>";
    }

    public static boolean isNotRemoved(final Object value) {
        return value != INSTANCE;
    }

    public static boolean isRemoved(final Object value) {
        return value == INSTANCE;
    }

    public static Object nullToRemoved(final @Nullable Object value) {
        return value == null ? INSTANCE : value;
    }

    public static @Nullable Object removedToNull(final Object value) {
        return value == INSTANCE ? null : value;
    }
}
