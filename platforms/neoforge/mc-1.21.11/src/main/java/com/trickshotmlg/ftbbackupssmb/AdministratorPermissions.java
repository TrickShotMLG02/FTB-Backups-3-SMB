package com.trickshotmlg.ftbbackupssmb;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

import java.util.Objects;

/** Minecraft 1.21.11 mapping for the administrator permission required by these commands. */
final class AdministratorPermissions {
    private AdministratorPermissions() { }

    static boolean canExecute(CommandSourceStack source) {
        return isAdministrator(source.permissions());
    }

    static boolean canReceiveCompletion(MinecraftServer server, ServerPlayer player) {
        return isAdministrator(player.permissions());
    }

    static boolean isAdministrator(PermissionSet permissions) {
        return Objects.requireNonNull(permissions).hasPermission(Permissions.COMMANDS_ADMIN);
    }
}
