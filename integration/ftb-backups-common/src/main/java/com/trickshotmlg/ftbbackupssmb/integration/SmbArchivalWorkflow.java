package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.BackupService;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Shared local-archive replication and restoration workflow for FTB API adapters. */
public final class SmbArchivalWorkflow {
    private final Supplier<SmbAddonSettings> settings;
    private final Function<String, String> environment;
    private final StorageFactory storageFactory;

    public SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                               StorageFactory storageFactory) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
    }

    /**
     * Creates FTB's local ZIP, then publishes and verifies a remote copy before returning its exact size.
     * The local archive is retained if remote publication fails.
     */
    public long createArchive(Path archivePath, java.util.Map<Path, String> manifest, int compressionLevel,
                              Consumer<String> progress, Consumer<String> log) throws Exception {
        ArchiveManifest archiveManifest = FtbManifestAdapter.adapt(manifest);
        if (compressionLevel < 0 || compressionLevel > 9) {
            throw new IllegalArgumentException("FTB compression level must be between 0 and 9");
        }
        Path destination = archivePath.toAbsolutePath().normalize();
        Path parent = destination.getParent();
        if (parent == null || destination.getFileName() == null) throw new IOException("Invalid FTB archive destination");
        Files.createDirectories(parent);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(destination.toString());

        Path temporary = parent.resolve("." + destination.getFileName() + "." + UUID.randomUUID() + ".part");
        boolean finalized = false;
        Exception primary = null;
        try {
            Set<String> fileNames = archiveManifest.entries().stream().map(entry -> entry.name().replace('\\', '/'))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            ArchiveResult created = ZipArchives.create(archiveManifest, temporary, compressionLevel, update ->
                    notifyFileProgress(fileNames, progress, update));
            Files.move(temporary, destination);
            finalized = true;

            SmbAddonSettings operationSettings = settings.get();
            SmbConfiguration smbConfiguration = operationSettings.toSmbConfiguration(environment);
            RemotePath remote = operationSettings.remotePath(destination.getFileName().toString());
            sendLog(log, "Replicating local backup " + destination.getFileName() + " to SMB with "
                    + operationSettings.verification() + " verification");
            try (Storage storage = storageFactory.open(smbConfiguration)) {
                new BackupService(storage).replicate(destination, remote, operationSettings.backupOptions(), null);
            } catch (Exception failure) {
                sendLog(log, "SMB replication failed for local backup " + destination.getFileName() + " ("
                        + failure.getClass().getSimpleName() + ")");
                throw failure;
            }
            sendLog(log, "Published verified SMB backup " + remote);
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

    /** Restores the validated local ZIP without resolving SMB credentials or opening a connection. */
    public void restoreArchive(Path archive, Path destination, Consumer<String> progress) throws IOException {
        ZipArchives.extract(archive, destination, true, ExtractionLimits.defaults(), update -> {
            if (!update.currentEntry().endsWith("/")) sendProgress(progress, update.currentEntry());
        });
    }

    private static void notifyFileProgress(Set<String> fileNames, Consumer<String> progress, ArchiveProgress update) {
        if (fileNames.contains(update.currentEntry())) sendProgress(progress, update.currentEntry());
    }

    private static void sendProgress(Consumer<String> progress, String fileName) {
        if (progress != null) progress.accept(fileName);
    }

    private static void sendLog(Consumer<String> log, String message) {
        if (log != null) log.accept(message);
    }

    @FunctionalInterface
    public interface StorageFactory {
        Storage open(SmbConfiguration configuration) throws StorageException;
    }
}
