package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.BackupService;
import com.trickshotmlg.ftbbackupssmb.config.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import dev.ftb.mods.ftbbackups.api.IArchivalPlugin;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;

/** FTB adapter that retains its local ZIP and publishes a verified copy to SMB. */
public final class SmbArchivalPlugin implements IArchivalPlugin {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath("ftbbackupssmb", "smb");

    private final Supplier<SmbAddonSettings> settings;
    private final Function<String, String> environment;
    private final StorageFactory storageFactory;

    public SmbArchivalPlugin(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                             StorageFactory storageFactory) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
    }

    @Override public ResourceLocation getId() { return ID; }
    @Override public String getFileExtension() { return "zip"; }

    @Override
    public long createArchive(ArchivalContext context) throws Exception {
        ArchiveManifest manifest = FtbManifestAdapter.adapt(context.manifest());
        if (context.compressionLevel() < 0 || context.compressionLevel() > 9) {
            throw new IllegalArgumentException("FTB compression level must be between 0 and 9");
        }
        Path destination = context.archivePath().toAbsolutePath().normalize();
        Path parent = destination.getParent();
        if (parent == null || destination.getFileName() == null) throw new IOException("Invalid FTB archive destination");
        Files.createDirectories(parent);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(destination.toString());

        Path temporary = parent.resolve("." + destination.getFileName() + "." + UUID.randomUUID() + ".part");
        boolean finalized = false;
        Exception primary = null;
        try {
            Set<String> fileNames = manifest.entries().stream().map(entry -> entry.name().replace('\\', '/'))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            ArchiveResult created = ZipArchives.create(manifest, temporary, context.compressionLevel(), progress ->
                    notifyFileProgress(context, fileNames, progress));
            Files.move(temporary, destination);
            finalized = true;

            SmbAddonSettings operationSettings = settings.get();
            var smbConfiguration = operationSettings.toSmbConfiguration(environment);
            RemotePath remote = operationSettings.remotePath(destination.getFileName().toString());
            context.logger().info("Replicating local backup {} to SMB with {} verification",
                    destination.getFileName(), operationSettings.verification());
            try (Storage storage = storageFactory.open(smbConfiguration)) {
                new BackupService(storage).replicate(destination, remote, operationSettings.backupOptions(), null);
            } catch (Exception failure) {
                context.logger().error("SMB replication failed for local backup {} ({})",
                        destination.getFileName(), failure.getClass().getSimpleName());
                throw failure;
            }
            context.logger().info("Published verified SMB backup {}", remote);
            return created.archiveBytes();
        } catch (Exception failure) {
            primary = failure;
            throw failure;
        } finally {
            if (!finalized) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanup) {
                    if (primary != null) primary.addSuppressed(cleanup);
                    else throw cleanup;
                }
            }
        }
    }

    @Override
    public void restoreArchive(RestorationContext context) throws Exception {
        Path archive = context.archivePath();
        ZipArchives.extract(archive, context.destinationFolder(), true, ExtractionLimits.defaults(), progress -> {
            if (!progress.currentEntry().endsWith("/")) context.notifyProcessingFile(progress.currentEntry());
        });
    }

    private static void notifyFileProgress(ArchivalContext context, Set<String> names, ArchiveProgress progress) {
        if (names.contains(progress.currentEntry())) context.notifyProcessingFile(progress.currentEntry());
    }

    @FunctionalInterface
    public interface StorageFactory {
        Storage open(com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration configuration)
                throws com.trickshotmlg.ftbbackupssmb.storage.StorageException;
    }
}
