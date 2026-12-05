package com.trickshotmlg.ftbbackupssmb;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationManager;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationResult;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;


/** Registers the initial administrator command entry point for the Minecraft 1.21.1 target. */
final class AdministratorCommands {
    private static final String HELP = "FTBBackupsSMB administrator commands: help, list [page], status";

    private AdministratorCommands() { }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("ftbbackupssmb")
                .requires(source -> source.hasPermission(3))
                .executes(context -> showHelp(context.getSource()))
                .then(Commands.literal("help")
                        .executes(context -> showHelp(context.getSource())))
                .then(Commands.literal("list")
                        .executes(context -> list(context.getSource(), 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(context -> list(context.getSource(), IntegerArgumentType.getInteger(context, "page")))))
                .then(Commands.literal("status")
                        .executes(context -> status(context.getSource()))));
    }

    private static int showHelp(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal(HELP), false);
        return 1;
    }

    private static int status(CommandSourceStack source) {
        RemoteBackupOperationManager manager = FTBBackupsSMB.administratorManager(source.getServer());
        String text;
        if (manager == null) {
            text = "Remote administrator operations are unavailable";
        } else {
            RemoteBackupOperationManager.StatusSnapshot status = manager.status();
            if (status.shuttingDown()) text = "Remote administrator operations are shutting down";
            else if (!status.active()) text = "Remote administrator operations are idle";
            else text = "Remote administrator operation running: " + status.operation().orElseThrow().name().toLowerCase()
                    + " (" + status.operationId().orElseThrow() + ")";
        }
        source.sendSuccess(() -> Component.literal(text), false);
        return 1;
    }

    private static int list(CommandSourceStack source, int page) {
        RemoteBackupOperationManager manager = FTBBackupsSMB.administratorManager(source.getServer());
        if (manager == null) {
            source.sendFailure(Component.literal("Remote administrator operations are unavailable for this server"));
            return 0;
        }
        RemoteBackupOperationManager.Submission<RemoteBackupInventoryResult> submission =
                manager.submit(RemoteBackupAdministration.inventory());
        switch (submission.status()) {
            case REJECTED_BUSY -> {
                source.sendFailure(Component.literal("Another remote administrator operation is already running"));
                return 0;
            }
            case REJECTED_SHUTDOWN -> {
                source.sendFailure(Component.literal("Remote administrator operations are shutting down"));
                return 0;
            }
            case ACCEPTED -> source.sendSuccess(() -> Component.literal("Remote inventory request accepted"), false);
        }

        MinecraftServer server = source.getServer();
        ServerPlayer initiatingPlayer = source.getEntity() instanceof ServerPlayer player ? player : null;
        submission.completion().orElseThrow().whenComplete((completion, failure) -> server.execute(() -> {
            if (FTBBackupsSMB.administratorManager(server) != manager || !deliverable(source, initiatingPlayer, server)) return;
            if (failure != null) {
                source.sendFailure(Component.literal("Remote inventory operation failed"));
                return;
            }
            if (completion.result().isEmpty()) {
                source.sendFailure(Component.literal("Remote inventory operation did not complete"));
                return;
            }
            RemoteBackupOperationResult<RemoteBackupInventoryResult> operation = completion.result().orElseThrow();
            if (operation.value().isEmpty()) {
                source.sendFailure(Component.literal(operation.failure().map(RemoteBackupOperationResult.Failure::message)
                        .orElse("Remote inventory operation failed")));
                return;
            }
            InventoryPage inventoryPage;
            try {
                inventoryPage = InventoryPage.of(operation.value().orElseThrow(), page);
            } catch (IllegalArgumentException outOfRange) {
                source.sendFailure(Component.literal("Requested page is outside the inventory"));
                return;
            }
            String header = "Remote backups, page " + inventoryPage.page() + "/" + inventoryPage.pageCount()
                    + (inventoryPage.complete() ? "" : " (INCOMPLETE INVENTORY)");
            source.sendSuccess(() -> Component.literal(header), false);
            if (inventoryPage.lines().isEmpty()) source.sendSuccess(() -> Component.literal("No remote ZIP archives found"), false);
            inventoryPage.lines().forEach(line -> source.sendSuccess(() -> Component.literal(line), false));
            inventoryPage.diagnostics().forEach(message -> source.sendFailure(Component.literal("Inventory warning: " + message)));
        }));
        return 1;
    }

    private static boolean deliverable(CommandSourceStack source, ServerPlayer player, MinecraftServer server) {
        if (server.isStopped() || !source.hasPermission(3)) return false;
        if (player == null) return source.getEntity() == null;
        return server.getPlayerList().getPlayer(player.getUUID()) == player;
    }
}
