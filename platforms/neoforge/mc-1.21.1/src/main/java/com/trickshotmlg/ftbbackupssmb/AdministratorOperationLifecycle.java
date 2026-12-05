package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.config.SmbModConfig;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationManager;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import net.minecraft.server.MinecraftServer;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.Map;

/** Owns one remote administrator manager for each active 1.21.1 server instance. */
final class AdministratorOperationLifecycle {
    private static final Logger LOGGER = LoggerFactory.getLogger(AdministratorOperationLifecycle.class);
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(2);

    private final Map<MinecraftServer, RemoteBackupOperationManager> managers = new IdentityHashMap<>();
    private RemoteBackupOperationManager unfinishedManager;

    synchronized void serverStarting(ServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        if (managers.containsKey(server)) return;
        if (unfinishedManager != null) {
            RemoteBackupOperationManager.ShutdownResult status = unfinishedManager.shutdown(Duration.ZERO);
            if (!status.terminated()) {
                LOGGER.error("Previous FTBBackupsSMB administrator worker is still stopping; remote commands remain unavailable");
                return;
            }
            unfinishedManager = null;
        }

        Path downloads = server.getServerDirectory().resolve("ftbbackupssmb").resolve("downloads");
        RemoteBackupAdministration administration = new RemoteBackupAdministration(
                SmbModConfig::snapshot, System::getenv, SmbStorage::new, downloads);
        managers.put(server, new RemoteBackupOperationManager(administration));
    }

    synchronized void serverStopping(ServerStoppingEvent event) {
        RemoteBackupOperationManager manager = managers.remove(event.getServer());
        if (manager == null) return;
        RemoteBackupOperationManager.ShutdownResult result = manager.shutdown(SHUTDOWN_WAIT);
        if (!result.terminated()) {
            unfinishedManager = manager;
            LOGGER.warn("FTBBackupsSMB administrator worker did not terminate within {} seconds; its worker retains ownership of any active SMB connection",
                    SHUTDOWN_WAIT.toSeconds());
        }
    }

    synchronized RemoteBackupOperationManager manager(MinecraftServer server) {
        return unfinishedManager == null ? managers.get(server) : null;
    }
}
