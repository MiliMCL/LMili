package net.minecraft.util.datafix.fixes;

import com.mojang.datafixers.DSL;
import com.mojang.datafixers.DataFix;
import com.mojang.datafixers.TypeRewriteRule;
import com.mojang.datafixers.schemas.Schema;
import com.mojang.serialization.Dynamic;

public class BlendingDataNoValueHeightFix extends DataFix {
    public BlendingDataNoValueHeightFix(final Schema outputSchema) {
        super(outputSchema, false);
    }

    @Override
    protected TypeRewriteRule makeRule() {
        return this.fixTypeEverywhereTyped(
            "BlendingDataNoValueHeightFix",
            this.getInputSchema().getType(References.CHUNK),
            chunk -> chunk.update(DSL.remainderFinder(), BlendingDataNoValueHeightFix::fix)
        );
    }

    private static Dynamic<?> fix(final Dynamic<?> chunk) {
        return chunk.update(
            "blending_data",
            blendingData -> blendingData.update("heights", heights -> heights.createList(heights.asStream().map(BlendingDataNoValueHeightFix::fixHeightValue)))
        );
    }

    private static Dynamic<?> fixHeightValue(final Dynamic<?> height) {
        double heightValue = height.asDouble(Double.MAX_VALUE);
        return heightValue == Double.MAX_VALUE ? height.createFloat(Float.MAX_VALUE) : height.createFloat((float)heightValue);
    }
}
