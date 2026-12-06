package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveLimitException;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.BackupService;
import com.trickshotmlg.ftbbackupssmb.backup.BackupOptions;
import com.trickshotmlg.ftbbackupssmb.backup.BackupNamespaceLock;
import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.CurrentBackupIntegrityException;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionService;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionResult;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionPolicy;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionExecutionException;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventory;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerifier;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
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
    private final Supplier<ExtractionLimits> archiveLimits;

    public SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                               StorageFactory storageFactory) {
        this(settings, environment, storageFactory, () -> null);
    }

    public SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                               StorageFactory storageFactory, Supplier<Path> protectedConfigFile) {
        this(settings, environment, storageFactory, protectedConfigFile, ExtractionLimits::defaults);
    }

    SmbArchivalWorkflow(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                        StorageFactory storageFactory, Supplier<Path> protectedConfigFile,
                        Supplier<ExtractionLimits> archiveLimits) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
        this.protectedConfigFile = Objects.requireNonNull(protectedConfigFile);
        this.archiveLimits = Objects.requireNonNull(archiveLimits);
    }

    /**
     * Creates an archive using the configured creation mode and returns its exact compressed size.
     * LOCAL_FIRST retains the local archive if publication or required ownership registration cannot be confirmed;
     * REMOTE_ONLY streams directly to SMB and requires confirmed managed ownership and current-backup integrity.
     * Ownership registration is independent from optional retention.
     */
    public long createArchive(Path archivePath, java.util.Map<Path, String> manifest, int compressionLevel,
                              Consumer<String> progress, Consumer<String> log) throws Exception {
        SmbAddonSettings operationSettings = Objects.requireNonNull(settings.get(), "settings snapshot");
        ArchiveManifest archiveManifest = FtbManifestAdapter.adapt(manifest, protectedConfigFile.get());
        if (compressionLevel < 0 || compressionLevel > 9) {
            throw new IllegalArgumentException("FTB compression level must be between 0 and 9");
        }
        ExtractionLimits operationLimits = Objects.requireNonNull(archiveLimits.get(), "archive limits");
        ZipArchives.validateCreationManifest(archiveManifest, operationLimits);
        Path destination = archivePath.toAbsolutePath().normalize();
        if (operationSettings.creationMode() == BackupCreationMode.REMOTE_ONLY) {
            return createRemoteOnlyArchive(operationSettings, destination, archiveManifest, compressionLevel, operationLimits, progress, log);
        }
        var backupOptions = new BackupOptions(6, operationSettings.verification(), operationLimits);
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
            ArchiveResult created = ZipArchives.create(archiveManifest, temporary, compressionLevel, operationLimits, update ->
                    notifyFileProgress(fileNames, progress, update));
            if (operationSettings.deleteLocalAfterUpload() && operationSettings.effectiveOwnershipEnabled()
                    && operationSettings.verification() == VerificationPolicy.SHA256) {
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
                boolean ownershipRequired = operationSettings.effectiveOwnershipEnabled();
                boolean ownershipConfirmed = false;
                boolean currentArchiveSafeToClean = true;
                String ownerId = null;
                RetentionPolicy policy = null;
                if (ownershipRequired) {
                    try {
                        ownerId = operationSettings.validatedEffectiveOwnerId();
                    } catch (RuntimeException invalid) {
                        sendLogSafely(log, "Remote ownership registration was not attempted because its configuration is invalid ("
                                + invalid.getClass().getSimpleName() + ")");
                        currentArchiveSafeToClean = false;
                    }
                }
                if (operationSettings.retentionEnabled()) {
                    try {
                        policy = operationSettings.retentionPolicy();
                    } catch (RuntimeException invalid) {
                        currentArchiveSafeToClean = false;
                        sendLogSafely(log, "Remote retention configuration is invalid; retention was not applied and the local fallback will be preserved ("
                                + invalid.getClass().getSimpleName() + ")");
                    }
                }
                if (ownerId != null) {
                    ManagedBackup managed = new ManagedBackup(ownerId, remote, java.time.Instant.now(),
                            published.archiveResult().archiveBytes(), published.sha256());
                    try {
                        try (Storage storage = storageFactory.open(smbConfiguration)) {
                            new BackupOwnershipStore(storage, RemotePath.of(""), ownerId).publish(managed);
                        }
                        ownershipConfirmed = true;
                        sendLogSafely(log, "Registered ownership metadata for remote backup " + remote);
                    } catch (Exception registrationFailure) {
                        sendLogSafely(log, "Remote archive publication succeeded, but ownership registration failed or could not be confirmed ("
                                + registrationFailure.getClass().getSimpleName() + ")");
                    }

                    if (ownershipConfirmed && policy != null) {
                        try (Storage storage = storageFactory.open(smbConfiguration)) {
                            RetentionResult retained = new RetentionService(storage).execute(RemotePath.of(""), policy, managed, java.time.Instant.now());
                            sendLogSafely(log, "Remote retention completed: deleted " + retained.deleted().size() + " backup(s), reclaimed " + retained.reclaimedBytes() + " bytes"
                                    + (retained.limitsSatisfied() ? "" : "; limits remain unmet while protected backups are retained"));
                        } catch (CurrentBackupIntegrityException currentFailure) {
                            currentArchiveSafeToClean = false;
                            sendLogSafely(log, "Remote archive ownership was registered, but current archive integrity could not be confirmed; retention did not complete ("
                                    + currentFailure.getClass().getSimpleName() + ")");
                        } catch (RetentionExecutionException olderBackupFailure) {
                            // Retention throws this only after checking that the current archive is correctly registered and intact.
                            // The failed cleanup is limited to an older candidate; the newly published backup remains usable.
                            if (hasSuppressedFailure(olderBackupFailure)) {
                                currentArchiveSafeToClean = false;
                                sendLogSafely(log, "Retention failed on an older backup and resource cleanup also failed; kept the current local archive because operation outcome is uncertain ("
                                        + olderBackupFailure.getClass().getSimpleName() + ")");
                            } else {
                                sendLogSafely(log, "Current remote backup remains registered and verified, but retention failed on an older backup ("
                                        + olderBackupFailure.getClass().getSimpleName() + ")");
                            }
                        } catch (Exception retentionFailure) {
                            currentArchiveSafeToClean = false;
                            sendLogSafely(log, "Ownership was registered, but retention did not complete and current backup safety could not be reconfirmed ("
                                    + retentionFailure.getClass().getSimpleName() + ")");
                        }
                    }
                }
                if (ownershipConfirmed && !operationSettings.retentionEnabled() && operationSettings.deleteLocalAfterUpload()) {
                    try (Storage storage = storageFactory.open(smbConfiguration)) {
                        verifyCurrentManagedArchive(storage, remote);
                    } catch (Exception verificationFailure) {
                        currentArchiveSafeToClean = false;
                        sendLogSafely(log, "Remote ownership was registered, but current archive integrity could not be reconfirmed; kept the local archive ("
                                + verificationFailure.getClass().getSimpleName() + ")");
                    }
                }
                if (operationSettings.deleteLocalAfterUpload()) {
                    if (!ownershipRequired) {
                        sendLogSafely(log, "Kept local archive because managed ownership registration is disabled; enable ownership.enabled to allow safe deletion without enabling remote retention: "
                                + destination.getFileName());
                    } else if (!ownershipConfirmed) {
                        sendLogSafely(log, "Kept local archive because remote ownership registration was not confirmed: " + destination.getFileName());
                    } else if (!currentArchiveSafeToClean) {
                        sendLogSafely(log, "Kept local archive because current remote backup integrity or ownership could not be reconfirmed: " + destination.getFileName());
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

    /** Streams a ZIP to SMB without creating or replacing FTB's assigned local archive path. */
    private long createRemoteOnlyArchive(SmbAddonSettings operationSettings, Path destination, ArchiveManifest manifest,
                                        int compressionLevel, ExtractionLimits operationLimits,
                                        Consumer<String> progress, Consumer<String> log)
            throws IOException {
        String ownerId = operationSettings.validateRemoteOnlyConfiguration();
        RetentionPolicy policy = operationSettings.retentionPolicy();
        if (destination.getParent() == null || destination.getFileName() == null)
            throw new IOException("Invalid FTB archive destination");
        requireAssignedArchiveAbsent(destination);
        SmbConfiguration smbConfiguration = operationSettings.toSmbConfiguration(environment);
        RemotePath remote = operationSettings.remotePath(destination.getFileName().toString());
        var backupOptions = new BackupOptions(compressionLevel, operationSettings.verification(), operationLimits);
        Set<String> fileNames = manifest.entries().stream().map(entry -> entry.name().replace('\\', '/'))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());

        if (operationSettings.deleteLocalAfterUpload()) {
            sendLogSafely(log, "Remote-only mode creates no local ZIP; backup.delete_local_after_upload has no effect");
        }

        synchronized (BackupNamespaceLock.lockFor(RemotePath.of(""))) {
            requireAssignedArchiveAbsent(destination);
            com.trickshotmlg.ftbbackupssmb.backup.BackupResult published;
            try (Storage storage = storageFactory.open(smbConfiguration)) {
                published = new BackupService(storage).create(manifest, remote, backupOptions, update -> {
                    if (update.stage() == com.trickshotmlg.ftbbackupssmb.backup.BackupProgress.Stage.ARCHIVING
                            && update.archiveProgress() != null) {
                        notifyFileProgress(fileNames, progress, update.archiveProgress());
                    }
                });
            } catch (Exception failure) {
                sendLogSafely(log, "Remote-only archive publication or storage closure failed; a remote archive may exist without confirmed publication ("
                        + safeFailureType(failure) + ")");
                throw remoteOnlyFailure("archive publication", failure);
            }

            ManagedBackup managed = new ManagedBackup(ownerId, remote, java.time.Instant.now(),
                    published.archiveResult().archiveBytes(), published.sha256());
            try (Storage storage = storageFactory.open(smbConfiguration)) {
                new BackupOwnershipStore(storage, RemotePath.of(""), ownerId).publish(managed);
            } catch (Exception failure) {
                sendLogSafely(log, "Remote archive publication succeeded, but ownership registration failed or is uncertain; the archive may remain without confirmed managed recovery eligibility ("
                        + safeFailureType(failure) + ")");
                throw remoteOnlyFailure("ownership registration; the finalized remote archive was preserved", failure);
            }

            if (policy == null) {
                try (Storage storage = storageFactory.open(smbConfiguration)) {
                    verifyCurrentManagedArchive(storage, remote);
                } catch (Exception failure) {
                    sendLogSafely(log, "Remote archive and ownership were written, but current managed integrity could not be confirmed ("
                            + safeFailureType(failure) + ")");
                    throw remoteOnlyFailure("current managed archive verification", failure);
                }
            } else {
                try (Storage storage = storageFactory.open(smbConfiguration)) {
                    RetentionResult retained = new RetentionService(storage).execute(RemotePath.of(""), policy, managed, java.time.Instant.now());
                    sendLogSafely(log, "Remote retention completed: deleted " + retained.deleted().size() + " backup(s), reclaimed "
                            + retained.reclaimedBytes() + " bytes"
                            + (retained.limitsSatisfied() ? "" : "; limits remain unmet while protected backups are retained"));
                    if (!retained.metadataCleanupFailures().isEmpty()) {
                        sendLogSafely(log, "Remote-only backup is verified and managed, but older retention metadata cleanup had "
                                + retained.metadataCleanupFailures().size() + " failure(s)");
                    }
                } catch (CurrentBackupIntegrityException failure) {
                    sendLogSafely(log, "Remote-only backup ownership exists, but current archive integrity failed; callback success was withheld ("
                            + safeFailureType(failure) + ")");
                    throw remoteOnlyFailure("current archive integrity verification", failure);
                } catch (RetentionExecutionException failure) {
                    if (hasSuppressedFailure(failure)) {
                        sendLogSafely(log, "Remote-only retention failed on an older candidate and storage cleanup was uncertain; callback success was withheld ("
                                + safeFailureType(failure) + ")");
                        throw remoteOnlyFailure("retention cleanup with uncertain storage closure", failure);
                    }
                    // RetentionExecutionException is raised only after the current registered archive passed its integrity checks.
                    sendLogSafely(log, "Remote-only backup is verified and managed; retention failed on an older backup ("
                            + safeFailureType(failure) + ")");
                } catch (Exception failure) {
                    sendLogSafely(log, "Remote-only backup is published and managed, but retention or storage closure is uncertain; callback success was withheld ("
                            + safeFailureType(failure) + ")");
                    throw remoteOnlyFailure("retention or storage closure", failure);
                }
            }

            try {
                requireAssignedArchiveAbsent(destination);
            } catch (IOException appeared) {
                sendLogSafely(log, "Remote-only backup is managed remotely, but an object appeared at FTB's assigned local archive path; callback success was withheld");
                throw appeared;
            }
            sendLogSafely(log, "Created verified managed remote-only backup " + remote + " (" + published.archiveResult().archiveBytes() + " bytes)");
            return published.archiveResult().archiveBytes();
        }
    }

    private static void requireAssignedArchiveAbsent(Path destination) throws IOException {
        try {
            Files.readAttributes(destination, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            throw new FileAlreadyExistsException("FTB-assigned local archive path is occupied: " + destination.getFileName());
        } catch (java.nio.file.NoSuchFileException absent) {
            // Only a confirmed missing object is acceptable; access and provider errors propagate.
        }
    }

    private static IOException remoteOnlyFailure(String stage, Exception failure) {
        return new IOException("Remote-only backup failed during " + stage + " (" + safeFailureType(failure) + ")");
    }

    private static String safeFailureType(Exception failure) {
        if (failure instanceof ArchiveLimitException limitFailure) return limitFailure.getMessage();
        return failure instanceof StorageException storageFailure
                ? "storage " + storageFailure.kind().name().toLowerCase(java.util.Locale.ROOT)
                : failure.getClass().getSimpleName();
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

    private static boolean hasSuppressedFailure(Throwable failure) {
        Set<Throwable> visited = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = failure; current != null && visited.add(current); current = current.getCause()) {
            if (current.getSuppressed().length > 0) return true;
        }
        return false;
    }

    /** Reuses managed inventory selection and streamed verification before deleting without a retention pass. */
    private static void verifyCurrentManagedArchive(Storage storage, RemotePath remote) throws IOException {
        RemoteBackupInventory inventoryService = new RemoteBackupInventory(storage);
        var inventory = inventoryService.scan(RemotePath.of(""));
        if (!inventory.complete()) throw new IOException("Managed archive inventory is incomplete");
        RemoteBackupEntry selected = inventory.entries().stream().filter(entry -> entry.path().equals(remote)).findFirst()
                .orElseThrow(() -> new IOException("Current managed archive is absent from inventory"));
        if (selected.status() != RemoteBackupEntry.Status.MANAGED_SIZE_MATCH)
            throw new IOException("Current managed archive is not uniquely selectable");
        RemoteBackupVerificationResult verification = new RemoteBackupVerifier(storage).verify(RemotePath.of(""), selected);
        if (verification.status() != RemoteBackupVerificationResult.Status.VERIFIED)
            throw new IOException("Current managed archive verification failed (" + verification.status() + ")");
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
