package com.trickshotmlg.ftbbackupssmb;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/** Registers the initial administrator command entry point for the Minecraft 1.21.1 target. */
final class AdministratorCommands {
    private static final String HELP = "FTBBackupsSMB administrator commands";

    private AdministratorCommands() { }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("ftbbackupssmb")
                .requires(source -> source.hasPermission(3))
                .executes(context -> showHelp(context.getSource()))
                .then(Commands.literal("help")
                        .executes(context -> showHelp(context.getSource()))));
    }

    private static int showHelp(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal(HELP), false);
        return 1;
    }
}
