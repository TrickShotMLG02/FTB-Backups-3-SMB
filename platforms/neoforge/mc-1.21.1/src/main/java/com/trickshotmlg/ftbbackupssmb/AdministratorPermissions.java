package com.trickshotmlg.ftbbackupssmb;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/** Minecraft 1.21.1 permission-level checks for administrator commands and completion feedback. */
final class AdministratorPermissions {
    private AdministratorPermissions() { }

    static boolean canExecute(CommandSourceStack source) {
        return source.hasPermission(3);
    }

    static boolean canReceiveCompletion(MinecraftServer server, ServerPlayer player) {
        return isAdministrator(server.getProfilePermissions(player.getGameProfile()));
    }

    static boolean isAdministrator(int currentPermissionLevel) {
        return currentPermissionLevel >= 3;
    }
}
