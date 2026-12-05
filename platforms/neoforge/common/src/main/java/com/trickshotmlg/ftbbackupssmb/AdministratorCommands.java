package com.trickshotmlg.ftbbackupssmb;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationManager;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationResult;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupInspection;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;

import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;


/** Registers administrator commands using target-specific permission and lifecycle adapters. */
final class AdministratorCommands {
    private static final String HELP = "FTBBackupsSMB administrator commands: help, list [page], info <backup>, verify <backup>, download <backup>, status";

    private AdministratorCommands() { }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher,
                         Predicate<CommandSourceStack> commandPermission,
                         BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                         Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        dispatcher.register(Commands.literal("ftbbackupssmb")
                .requires(commandPermission)
                .executes(context -> showHelp(context.getSource()))
                .then(Commands.literal("help")
                        .executes(context -> showHelp(context.getSource())))
                .then(Commands.literal("list")
                        .executes(context -> list(context.getSource(), 1, completionPermission, managerProvider))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1))
                                .executes(context -> list(context.getSource(), IntegerArgumentType.getInteger(context, "page"), completionPermission, managerProvider))))
                .then(Commands.literal("status")
                        .executes(context -> status(context.getSource(), managerProvider)))
                .then(Commands.literal("info")
                        .then(Commands.argument("backup", StringArgumentType.string())
                                .executes(context -> inspect(context.getSource(), StringArgumentType.getString(context, "backup"), completionPermission, managerProvider))))
                .then(Commands.literal("verify")
                        .then(Commands.argument("backup", StringArgumentType.string())
                                .executes(context -> verify(context.getSource(), StringArgumentType.getString(context, "backup"), completionPermission, managerProvider))))
                .then(Commands.literal("download")
                        .then(Commands.argument("backup", StringArgumentType.string())
                                .executes(context -> download(context.getSource(), StringArgumentType.getString(context, "backup"), completionPermission, managerProvider)))));
    }

    private static int showHelp(CommandSourceStack source) {
        source.sendSuccess(() -> Component.literal(HELP), false);
        return 1;
    }

    private static int status(CommandSourceStack source,
                              Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        RemoteBackupOperationManager manager = managerProvider.apply(source.getServer());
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

    private static int list(CommandSourceStack source, int page,
                            BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                            Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        RemoteBackupOperationManager manager = managerProvider.apply(source.getServer());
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
            if (managerProvider.apply(server) != manager
                    || !deliverable(source, initiatingPlayer, server, completionPermission)) return;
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

    private static int inspect(CommandSourceStack source, String filename,
                                BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                                Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        return submit(source, RemoteBackupAdministration.inspect(filename), BackupOperationMessages::inspection,
                "Inspection", completionPermission, managerProvider);
    }

    private static int verify(CommandSourceStack source, String filename,
                              BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                              Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        return submit(source, RemoteBackupAdministration.verify(filename), BackupOperationMessages::verification,
                "Verification", completionPermission, managerProvider);
    }

    private static int download(CommandSourceStack source, String filename,
                                BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                                Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        return submit(source, RemoteBackupAdministration.download(filename), BackupOperationMessages::download,
                "Download", completionPermission, managerProvider);
    }

    private static <T> int submit(CommandSourceStack source, RemoteBackupAdministration.Request<T> request,
                                  Function<T, List<String>> formatter, String label,
                                  BiPredicate<MinecraftServer, ServerPlayer> completionPermission,
                                  Function<MinecraftServer, RemoteBackupOperationManager> managerProvider) {
        RemoteBackupOperationManager manager = managerProvider.apply(source.getServer());
        if (manager == null) {
            source.sendFailure(Component.literal("Remote administrator operations are unavailable for this server"));
            return 0;
        }
        RemoteBackupOperationManager.Submission<T> submission = manager.submit(request);
        if (submission.status() == RemoteBackupOperationManager.SubmissionStatus.REJECTED_BUSY) {
            source.sendFailure(Component.literal("Another remote administrator operation is already running"));
            return 0;
        }
        if (submission.status() == RemoteBackupOperationManager.SubmissionStatus.REJECTED_SHUTDOWN) {
            source.sendFailure(Component.literal("Remote administrator operations are shutting down"));
            return 0;
        }
        source.sendSuccess(() -> Component.literal(label + " request accepted"), false);
        MinecraftServer server = source.getServer();
        ServerPlayer initiatingPlayer = source.getEntity() instanceof ServerPlayer player ? player : null;
        submission.completion().orElseThrow().whenComplete((completion, failure) -> server.execute(() -> {
            if (managerProvider.apply(server) != manager
                    || !deliverable(source, initiatingPlayer, server, completionPermission)) return;
            if (failure != null) {
                source.sendFailure(Component.literal(label + " could not complete"));
                return;
            }
            if (completion.result().isEmpty()) {
                source.sendFailure(Component.literal(label + " did not complete"));
                return;
            }
            RemoteBackupOperationResult<T> result = completion.result().orElseThrow();
            result.value().ifPresent(value -> formatter.apply(value)
                    .forEach(line -> source.sendSuccess(() -> Component.literal(line), false)));
            result.failure().ifPresent(problem -> source.sendFailure(Component.literal(problem.message())));
            result.closeFailure().ifPresent(problem -> source.sendFailure(Component.literal(
                    "Result is preserved, but " + problem.message())));
        }));
        return 1;
    }

    private static boolean deliverable(CommandSourceStack source, ServerPlayer player, MinecraftServer server,
                                       BiPredicate<MinecraftServer, ServerPlayer> completionPermission) {
        if (server.isStopped()) return false;
        if (player == null) return source.getEntity() == null;
        return server.getPlayerList().getPlayer(player.getUUID()) == player
                && completionPermission.test(server, player);
    }
}
