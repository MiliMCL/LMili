package net.minecraft.server.commands;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import java.util.Collection;
import java.util.Collections;
import java.util.function.Predicate;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.ResourceKeyArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;

public class RecipeCommand {
    private static final SimpleCommandExceptionType ERROR_GIVE_FAILED = new SimpleCommandExceptionType(Component.translatable("commands.recipe.give.failed"));
    private static final SimpleCommandExceptionType ERROR_TAKE_FAILED = new SimpleCommandExceptionType(Component.translatable("commands.recipe.take.failed"));
    private static final Predicate<Recipe<?>> LEARNABLE_RECIPE = r -> !r.isSpecial();
    private static final CommandResponseTracker.Messages<ServerPlayer> RESPONSE_GIVE = CommandResponseTracker.messages(
        ERROR_GIVE_FAILED,
        (player, totalValue) -> Component.translatable("commands.recipe.give.success.single", totalValue, player.getDisplayName()),
        (playerCount, totalValue) -> Component.translatable("commands.recipe.give.success.multiple", totalValue, playerCount)
    );
    private static final CommandResponseTracker.Messages<ServerPlayer> RESPONSE_TAKE = CommandResponseTracker.messages(
        ERROR_TAKE_FAILED::create,
        (player, totalValue) -> Component.translatable("commands.recipe.take.success.single", totalValue, player.getDisplayName()),
        (playerCount, totalValue) -> Component.translatable("commands.recipe.take.success.multiple", totalValue, playerCount)
    );

    public static void register(final CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
            Commands.literal("recipe")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(
                    Commands.literal("give")
                        .then(
                            Commands.argument("targets", EntityArgument.players())
                                .then(
                                    Commands.argument("recipe", ResourceKeyArgument.key(Registries.RECIPE, LEARNABLE_RECIPE))
                                        .executes(
                                            c -> giveRecipes(
                                                c.getSource(),
                                                EntityArgument.getPlayers(c, "targets"),
                                                Collections.singleton(ResourceKeyArgument.getRecipe(c, "recipe"))
                                            )
                                        )
                                )
                                .then(
                                    Commands.literal("*")
                                        .executes(
                                            c -> giveRecipes(
                                                c.getSource(),
                                                EntityArgument.getPlayers(c, "targets"),
                                                c.getSource().getServer().getRecipeManager().getLearnableRecipes()
                                            )
                                        )
                                )
                        )
                )
                .then(
                    Commands.literal("take")
                        .then(
                            Commands.argument("targets", EntityArgument.players())
                                .then(
                                    Commands.argument("recipe", ResourceKeyArgument.key(Registries.RECIPE, LEARNABLE_RECIPE))
                                        .executes(
                                            c -> takeRecipes(
                                                c.getSource(),
                                                EntityArgument.getPlayers(c, "targets"),
                                                Collections.singleton(ResourceKeyArgument.getRecipe(c, "recipe"))
                                            )
                                        )
                                )
                                .then(
                                    Commands.literal("*")
                                        .executes(
                                            c -> takeRecipes(
                                                c.getSource(),
                                                EntityArgument.getPlayers(c, "targets"),
                                                c.getSource().getServer().getRecipeManager().getLearnableRecipes()
                                            )
                                        )
                                )
                        )
                )
        );
    }

    private static int giveRecipes(final CommandSourceStack source, final Collection<ServerPlayer> players, final Collection<RecipeHolder<?>> recipes) throws CommandSyntaxException {
        CommandResponseTracker<ServerPlayer> response = CommandResponseTracker.create();

        for (ServerPlayer player : players) {
            // Folia start - region threading
            response.track(player);
            player.getBukkitEntity().taskScheduler.schedule((ServerPlayer newPlayer) -> {
                newPlayer.awardRecipes(recipes);
            }, null, 1L);
            // Folia end - region threading
        }

        return response.sendFeedback(source, true, RESPONSE_GIVE);
    }

    private static int takeRecipes(final CommandSourceStack source, final Collection<ServerPlayer> players, final Collection<RecipeHolder<?>> recipes) throws CommandSyntaxException {
        CommandResponseTracker<ServerPlayer> response = CommandResponseTracker.create();

        for (ServerPlayer player : players) {
            // Folia start - region threading
            response.track(player);
            player.getBukkitEntity().taskScheduler.schedule((ServerPlayer newPlayer) -> {
                newPlayer.resetRecipes(recipes);
            }, null, 1L);
            // Folia end - region threading
        }

        return response.sendFeedback(source, true, RESPONSE_TAKE);
    }
}
