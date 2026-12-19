package net.minecraft.world.level.levelgen.structure.templatesystem;

import com.mojang.serialization.MapCodec;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;

public class AnyOfRuleTest extends RuleTest {
    public static final MapCodec<AnyOfRuleTest> CODEC = RuleTest.CODEC.listOf().fieldOf("rules").xmap(AnyOfRuleTest::new, t -> t.rules);
    private final List<RuleTest> rules;
    private final RuleTest[] rulesArray; // Paper - optimise chunk generation

    public AnyOfRuleTest(final List<RuleTest> rules) {
        this.rules = rules;
        this.rulesArray = rules.toArray(new RuleTest[0]); // Paper - optimise chunk generation
    }

    @Override
    public boolean test(final BlockState blockState, final BlockPos pos, final RandomSource random) {
        for (final RuleTest rule : this.rulesArray) { // Paper - optimise chunk generation
            if (rule.test(blockState, pos, random)) {
                return true;
            }
        }

        return false;
    }

    @Override
    protected RuleTestType<?> getType() {
        return RuleTestType.ANY_OF_TEST;
    }
}
