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

/** NeoForge entry point for the Minecraft 1.21.1 distribution. */
@Mod(FTBBackupsSMB.MOD_ID)
public final class FTBBackupsSMB {
    public static final String MOD_ID = "ftbbackupssmb";

    public FTBBackupsSMB(IEventBus modEventBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, SmbModConfig.SPEC, "ftbbackupssmb.toml");
        NeoForge.EVENT_BUS.addListener(this::registerArchivalPlugin);
        NeoForge.EVENT_BUS.addListener(this::registerCommands);
    }

    private void registerArchivalPlugin(RegisterArchivalPluginEvent event) {
        event.register(new SmbArchivalPlugin(SmbModConfig::snapshot, System::getenv, SmbStorage::new));
    }

    private void registerCommands(RegisterCommandsEvent event) {
        AdministratorCommands.register(event.getDispatcher());
    }
}
