package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.BackupService;
import com.trickshotmlg.ftbbackupssmb.backup.BackupNamespaceLock;
import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.CurrentBackupIntegrityException;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionService;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionResult;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionPolicy;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Shared local-archive replication and restoration workflow for FTB API adapters. */
public final class SmbArchivalWorkflow {
    private static final ConcurrentMap<Path, DestinationLock> RESTORATION_DESTINATIONS = new ConcurrentHashMap<>();
    private final Supplier<SmbAddonSettings> settings;
    private final Function<String, String> environment;
    private final StorageFactory storageFactory;
    private final Supplier<Path> protectedConfigFile;

    public SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                               StorageFactory storageFactory) {
        this(settings, environment, storageFactory, () -> null);
    }

    public SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                               StorageFactory storageFactory, Supplier<Path> protectedConfigFile) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
        this.protectedConfigFile = Objects.requireNonNull(protectedConfigFile);
    }

    /**
     * Creates FTB's local ZIP, then publishes and verifies a remote copy before returning its exact size.
     * The local archive is retained if remote publication fails. Optional local deletion happens only after
     * the storage instance closes successfully and only when this operation can identify its own archive.
     */
    public long createArchive(Path archivePath, java.util.Map<Path, String> manifest, int compressionLevel,
                              Consumer<String> progress, Consumer<String> log) throws Exception {
        SmbAddonSettings operationSettings = Objects.requireNonNull(settings.get(), "settings snapshot");
        var backupOptions = operationSettings.backupOptions();
        ArchiveManifest archiveManifest = FtbManifestAdapter.adapt(manifest, protectedConfigFile.get());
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
        LocalFileIdentity localIdentity = null;
        Exception primary = null;
        try {
            Set<String> fileNames = archiveManifest.entries().stream().map(entry -> entry.name().replace('\\', '/'))
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            ArchiveResult created = ZipArchives.create(archiveManifest, temporary, compressionLevel, update ->
                    notifyFileProgress(fileNames, progress, update));
            if (operationSettings.deleteLocalAfterUpload()) {
                try {
                    localIdentity = captureIdentity(temporary);
                } catch (IOException | SecurityException identityFailure) {
                    sendLogSafely(log, "Remote backup may succeed, but local archive cleanup is disabled because its file identity could not be verified");
                }
            }
            Files.move(temporary, destination);
            finalized = true;

            SmbConfiguration smbConfiguration = operationSettings.toSmbConfiguration(environment);
            RemotePath remote = operationSettings.remotePath(destination.getFileName().toString());
            sendLogSafely(log, "Replicating local backup " + destination.getFileName() + " to SMB with "
                    + operationSettings.verification() + " verification");
            // SMB storage is rooted at the configured directory, so root is the shared namespace key for this handle.
            synchronized (BackupNamespaceLock.lockFor(RemotePath.of(""))) {
                com.trickshotmlg.ftbbackupssmb.backup.BackupResult published;
                try (Storage storage = storageFactory.open(smbConfiguration)) {
                    published = new BackupService(storage).replicate(destination, remote, backupOptions, null);
                } catch (Exception failure) {
                    sendLogSafely(log, "SMB replication failed for local backup " + destination.getFileName() + " (" + failure.getClass().getSimpleName() + ")");
                    throw failure;
                }
                if (operationSettings.deleteLocalAfterUpload() && localIdentity != null) localIdentity = localIdentity.withRemoteDigest(published.sha256());
                sendLogSafely(log, "Published verified SMB backup " + remote);
                boolean currentArchiveUnverified = false;
                RetentionPolicy policy = null;
                try { policy = operationSettings.retentionPolicy(); }
                catch (RuntimeException invalid) { sendLogSafely(log, "Remote retention configuration is invalid; retention was not run: " + invalid.getMessage()); }
                if (policy != null) {
                    ManagedBackup managed = new ManagedBackup(policy.ownerId(), remote, java.time.Instant.now(),
                            published.archiveResult().archiveBytes(), published.sha256());
                    try (Storage storage = storageFactory.open(smbConfiguration)) {
                        BackupOwnershipStore ownership = new BackupOwnershipStore(storage, RemotePath.of(""), policy.ownerId());
                        ownership.publish(managed);
                        RetentionResult retained = new RetentionService(storage).execute(RemotePath.of(""), policy, managed, java.time.Instant.now());
                        sendLogSafely(log, "Remote retention completed: deleted " + retained.deleted().size() + " backup(s), reclaimed " + retained.reclaimedBytes() + " bytes"
                                + (retained.limitsSatisfied() ? "" : "; limits remain unmet while protected backups are retained"));
                    } catch (Exception retentionFailure) {
                        currentArchiveUnverified = retentionFailure instanceof CurrentBackupIntegrityException;
                        sendLogSafely(log, "Remote backup succeeded, but retention did not complete: " + retentionFailure.getClass().getSimpleName());
                    }
                }
                if (operationSettings.deleteLocalAfterUpload()) {
                    if (currentArchiveUnverified) {
                        sendLogSafely(log, "Kept local archive because the newly published remote archive could not be verified: " + destination.getFileName());
                    } else {
                        String cleanupIssue = deleteOwnedArchive(destination, localIdentity);
                        if (cleanupIssue != null) sendLogSafely(log, "Remote backup succeeded, but local archive cleanup did not: " + cleanupIssue);
                        else sendLogSafely(log, "Removed local archive after SHA-256 verified SMB publication: " + destination.getFileName());
                    }
                }
            }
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

    /**
     * Restores a validated local ZIP, or prepares a missing archive by exact filename from managed SMB storage.
     * Remote lookup validates current ownership and content but cannot prove historical identity with an FTB index
     * record. Extraction retains the existing overlay semantics and never replaces the destination directory.
     */
    public void restoreArchive(Path archive, Path destination, Consumer<String> progress) throws IOException {
        restoreArchive(archive, destination, progress, message ->
                System.getLogger(SmbArchivalWorkflow.class.getName()).log(System.Logger.Level.WARNING, message));
    }

    /** Same as {@link #restoreArchive(Path, Path, Consumer)} with a caller-provided cleanup warning sink. */
    public void restoreArchive(Path archive, Path destination, Consumer<String> progress,
                               Consumer<String> cleanupWarning) throws IOException {
        Objects.requireNonNull(archive);
        Objects.requireNonNull(destination);
        Objects.requireNonNull(cleanupWarning);
        Path normalizedDestination = destination.toAbsolutePath().normalize();
        DestinationLock destinationLock = RESTORATION_DESTINATIONS.compute(normalizedDestination, (path, current) -> {
            DestinationLock lock = current == null ? new DestinationLock() : current;
            lock.references++;
            return lock;
        });
        boolean locked = false;
        try {
            destinationLock.lock.lockInterruptibly();
            locked = true;
            restoreArchiveLocked(archive.toAbsolutePath().normalize(), normalizedDestination, progress, cleanupWarning);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Restoration was interrupted while waiting for this destination", interrupted);
        } finally {
            if (locked) destinationLock.lock.unlock();
            RESTORATION_DESTINATIONS.computeIfPresent(normalizedDestination, (path, current) -> {
                if (current != destinationLock) return current;
                return --current.references == 0 ? null : current;
            });
        }
    }

    private void restoreArchiveLocked(Path normalizedArchive, Path destination, Consumer<String> progress,
                                      Consumer<String> cleanupWarning) throws IOException {
        Path archiveDirectory = normalizedArchive.getParent();
        if (archiveDirectory == null) throw new IOException("Invalid FTB backup archive path");
        Path stagingRoot = archiveDirectory.resolve(".ftbbackupssmb-restore-staging");
        RestoreArchivePreparer preparer = new RestoreArchivePreparer(settings, environment, storageFactory, stagingRoot);
        PreparedRestoreArchive prepared = preparer.prepare(normalizedArchive);
        Throwable extractionFailure = null;
        try {
            boolean remotePrepared = prepared.source() == PreparedRestoreArchive.Source.VERIFIED_REMOTE;
            if (remotePrepared && destinationIsWithinStaging(destination.toAbsolutePath().normalize(), stagingRoot)) {
                throw new IOException("Restoration destination overlaps private archive staging");
            }
            List<Path> protectedArchives = new ArrayList<>();
            protectedArchives.add(normalizedArchive);
            protectedArchives.add(prepared.archive());
            prepared.downloadResult().flatMap(RemoteBackupDownloadResult::remainingTemporaryFile)
                    .ifPresent(protectedArchives::add);
            ZipArchives.extractRestorationArchive(prepared.archive(), destination, true, ExtractionLimits.defaults(), update -> {
                    if (!update.currentEntry().endsWith("/")) sendProgress(progress, update.currentEntry());
                }, protectedArchives, remotePrepared ? stagingRoot : null);
        } catch (IOException | RuntimeException | Error failure) {
            extractionFailure = failure;
            throw failure;
        } finally {
            try {
                prepared.close();
            } catch (IOException cleanupFailure) {
                if (extractionFailure != null) {
                    extractionFailure.addSuppressed(cleanupFailure);
                } else if (prepared.source() == PreparedRestoreArchive.Source.VERIFIED_REMOTE) {
                    sendLogSafely(cleanupWarning, "Restoration completed, but private verified-archive staging cleanup failed at "
                            + prepared.archive().getParent() + ": " + cleanupFailure.getMessage());
                } else {
                    throw cleanupFailure;
                }
            }
        }
    }

    private static boolean destinationIsWithinStaging(Path destination, Path stagingRoot) throws IOException {
        if (destination.startsWith(stagingRoot)) return true;
        return Files.exists(destination, LinkOption.NOFOLLOW_LINKS)
                && Files.exists(stagingRoot, LinkOption.NOFOLLOW_LINKS)
                && Files.isSameFile(destination, stagingRoot);
    }

    private static final class DestinationLock {
        private final ReentrantLock lock = new ReentrantLock();
        /** Accessed only from RESTORATION_DESTINATIONS.compute operations for this destination key. */
        private int references;
    }

    private static void notifyFileProgress(Set<String> fileNames, Consumer<String> progress, ArchiveProgress update) {
        if (fileNames.contains(update.currentEntry())) sendProgress(progress, update.currentEntry());
    }

    private static void sendProgress(Consumer<String> progress, String fileName) {
        if (progress != null) progress.accept(fileName);
    }

    private static void sendLogSafely(Consumer<String> log, String message) {
        if (log == null) return;
        try {
            log.accept(message);
        } catch (RuntimeException ignored) {
            // Cleanup is best effort after remote publication; a logging callback cannot turn it into a failure.
        }
    }

    private static LocalFileIdentity captureIdentity(Path archive) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(archive, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.isSymbolicLink()) return null;
        if (attributes.fileKey() == null && attributes.creationTime().equals(FileTime.fromMillis(0))) return null;
        String contentSha256 = sha256(archive);
        BasicFileAttributes afterHash = Files.readAttributes(archive, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!sameIdentity(attributes, afterHash)) return null;
        return new LocalFileIdentity(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime(),
                attributes.creationTime(), contentSha256, null);
    }

    /** Moves to a unique same-directory name before checking identity, so a replacement is never deleted. */
    private static String deleteOwnedArchive(Path archive, LocalFileIdentity expected) {
        if (expected == null) return "the filesystem does not expose a stable file identity; the local copy was retained";
        Path staged = archive.resolveSibling("." + archive.getFileName() + "." + UUID.randomUUID() + ".delete");
        try {
            Files.move(archive, staged);
        } catch (IOException | SecurityException e) {
            return "could not move the completed local archive for safe cleanup; the remote copy is available";
        }

        try {
            BasicFileAttributes stagedAttributes = Files.readAttributes(staged, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            boolean sameFile = sameIdentity(expected, stagedAttributes);
            boolean sameContent = expected.sourceSha256().equals(expected.remoteSha256())
                    && expected.sourceSha256().equals(sha256(staged));
            if (!sameFile || !sameContent) {
                try {
                    Files.move(staged, archive);
                    return "the local archive path changed during upload; the replacement was preserved";
                } catch (IOException | SecurityException restoreFailure) {
                    return "the local archive path changed and the replacement remains at " + staged.getFileName();
                }
            }
            Files.delete(staged);
            return null;
        } catch (IOException | SecurityException deletionFailure) {
            try {
                Files.move(staged, archive);
                return "could not delete the completed local archive; it was restored locally";
            } catch (IOException | SecurityException restoreFailure) {
                return "could not delete or restore the staged local archive " + staged.getFileName();
            }
        }
    }

    private static String sha256(Path path) throws IOException {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        byte[] buffer = new byte[64 * 1024];
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int count;
            while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static boolean sameIdentity(BasicFileAttributes expected, BasicFileAttributes actual) {
        if (!actual.isRegularFile() || actual.isSymbolicLink() || expected.size() != actual.size()
                || !expected.lastModifiedTime().equals(actual.lastModifiedTime())
                || !expected.creationTime().equals(actual.creationTime())) return false;
        return expected.fileKey() == null || expected.fileKey().equals(actual.fileKey());
    }

    private static boolean sameIdentity(LocalFileIdentity expected, BasicFileAttributes actual) {
        if (!actual.isRegularFile() || actual.isSymbolicLink() || expected.size() != actual.size()
                || !expected.lastModifiedTime().equals(actual.lastModifiedTime())
                || !expected.creationTime().equals(actual.creationTime())) return false;
        return expected.fileKey() == null || expected.fileKey().equals(actual.fileKey());
    }

    private record LocalFileIdentity(Object fileKey, long size, FileTime lastModifiedTime,
                                     FileTime creationTime, String sourceSha256, String remoteSha256) {
        LocalFileIdentity withRemoteDigest(String digest) {
            return new LocalFileIdentity(fileKey, size, lastModifiedTime, creationTime, sourceSha256, digest);
        }
    }

    @FunctionalInterface
    public interface StorageFactory {
        Storage open(SmbConfiguration configuration) throws StorageException;
    }
}
