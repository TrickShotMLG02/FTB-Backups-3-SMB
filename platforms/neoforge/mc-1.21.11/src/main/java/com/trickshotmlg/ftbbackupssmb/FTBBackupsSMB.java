package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.config.SmbModConfig;
import com.trickshotmlg.ftbbackupssmb.integration.SmbArchivalPlugin;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import dev.ftb.mods.ftbbackups.api.event.RegisterArchivalPluginEvent;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationManager;

/** NeoForge entry point for the Minecraft 1.21.11 distribution. */
@Mod(FTBBackupsSMB.MOD_ID)
public final class FTBBackupsSMB {
    public static final String MOD_ID = "ftbbackupssmb";
    private static volatile AdministratorOperationLifecycle administratorLifecycle;

    public FTBBackupsSMB(IEventBus modEventBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, SmbModConfig.SPEC, "ftbbackupssmb.toml");
        AdministratorOperationLifecycle lifecycle = new AdministratorOperationLifecycle();
        administratorLifecycle = lifecycle;
        NeoForge.EVENT_BUS.addListener((ServerAboutToStartEvent event) -> lifecycle.serverStarting(event.getServer()));
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> lifecycle.serverStopping(event.getServer()));
        NeoForge.EVENT_BUS.addListener(this::registerArchivalPlugin);
        NeoForge.EVENT_BUS.addListener(this::registerCommands);
    }

    private void registerArchivalPlugin(RegisterArchivalPluginEvent event) {
        event.register(new SmbArchivalPlugin(SmbModConfig::snapshot, System::getenv, SmbStorage::new));
    }

    private void registerCommands(RegisterCommandsEvent event) {
        AdministratorCommands.register(event.getDispatcher(), AdministratorPermissions::canExecute,
                AdministratorPermissions::canReceiveCompletion, server -> administratorLifecycle.manager(server));
    }

    static RemoteBackupOperationManager administratorManager(MinecraftServer server) {
        AdministratorOperationLifecycle lifecycle = administratorLifecycle;
        return lifecycle == null ? null : lifecycle.manager(server);
    }
}
