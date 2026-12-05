package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloader;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventory;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Prepares an FTB restoration archive without extracting it. Existing local ZIPs are validated and borrowed without
 * reading SMB settings. Missing local ZIPs are resolved by exact filename against a fresh, complete remote inventory,
 * then downloaded through the managed-only SHA-256, size and ZIP validation path. The exact filename and current
 * ownership record do not establish that the remote archive is historically identical to an FTB index record; the
 * preparation result is only a validated local archive, and this class never extracts or replaces restoration data.
 */
public final class RestoreArchivePreparer {
    private static final RemotePath REMOTE_DIRECTORY = RemotePath.of("");
    private static final String TEMP_PREFIX = ".ftbbackupssmb-restore-";

    private final Supplier<SmbAddonSettings> settings;
    private final Function<String, String> environment;
    private final SmbArchivalWorkflow.StorageFactory storageFactory;
    private final Path stagingRoot;

    /**
     * @param settings supplier for an immutable SMB settings snapshot, consulted only when the local ZIP is missing
     * @param environment existing credential resolver input; a nonempty configured environment password takes precedence
     * @param storageFactory creates the operation-owned storage connection
     * @param stagingRoot trusted private staging location, never supplied by a command or archive filename
     */
    public RestoreArchivePreparer(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                                  SmbArchivalWorkflow.StorageFactory storageFactory, Path stagingRoot) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
        this.stagingRoot = Objects.requireNonNull(stagingRoot).toAbsolutePath().normalize();
    }

    /**
     * Validates an existing local regular ZIP and returns it as borrowed. Only a genuinely absent path triggers a
     * remote lookup. The caller must close the returned handle after it has finished using the prepared archive.
     */
    public PreparedRestoreArchive prepare(Path trustedLocalArchive) throws PreparationException {
        Objects.requireNonNull(trustedLocalArchive);
        Path local = trustedLocalArchive.toAbsolutePath().normalize();
        LocalPathState localState = inspectLocalPath(local);
        if (localState == LocalPathState.PRESENT) {
            try {
                ZipArchives.validate(local, ExtractionLimits.defaults());
            } catch (IOException | RuntimeException invalid) {
                throw new PreparationException(Reason.INVALID_LOCAL_ARCHIVE,
                        "The existing local backup archive is invalid; remote fallback was not attempted", Optional.empty());
            }
            return PreparedRestoreArchive.borrowed(local);
        }

        String filename = local.getFileName() == null ? "" : local.getFileName().toString();
        RemotePath requested;
        try {
            requested = RemotePath.of(filename);
            String lowerFilename = filename.toLowerCase(Locale.ROOT);
            if (!lowerFilename.endsWith(".zip") || lowerFilename.endsWith(".part"))
                throw new IllegalArgumentException("not a completed ZIP");
            ManagedBackup.validateArchivePath(requested);
        } catch (IllegalArgumentException unsafe) {
            throw new PreparationException(Reason.INVALID_REMOTE_SELECTION,
                    "The missing local archive does not have a safe exact ZIP filename", Optional.empty());
        }

        SmbConfiguration connection = resolveConfiguration();
        Path operationDirectory = createOperationDirectory();
        Storage storage;
        try {
            storage = storageFactory.open(connection);
        } catch (StorageException openFailure) {
            Reason reason = openFailure.kind() == StorageException.Kind.AUTHENTICATION_FAILED
                    ? Reason.AUTHENTICATION_FAILED : Reason.STORAGE_CREATION_FAILED;
            PreparationException failure = new PreparationException(reason, reason == Reason.AUTHENTICATION_FAILED
                    ? "SMB authentication failed; check the configured username and password"
                    : "Unable to create the SMB storage connection", Optional.of(openFailure.kind()));
            cleanupAfterFailure(operationDirectory, failure);
            throw failure;
        } catch (RuntimeException openFailure) {
            PreparationException failure = new PreparationException(Reason.STORAGE_CREATION_FAILED,
                    "Unable to create the SMB storage connection", Optional.empty());
            cleanupAfterFailure(operationDirectory, failure);
            throw failure;
        } catch (Error fatal) {
            try { deleteOwnedTree(operationDirectory); }
            catch (IOException | RuntimeException cleanupFailure) { fatal.addSuppressed(cleanupFailure); }
            throw fatal;
        }

        PreparedRestoreArchive prepared = null;
        PreparationException operationFailure = null;
        try {
            RemoteBackupInventoryResult inventory = new RemoteBackupInventory(storage).scan(REMOTE_DIRECTORY);
            if (!inventory.complete()) {
                Optional<StorageException.Kind> storageKind = inventory.diagnostics().stream()
                        .flatMap(diagnostic -> diagnostic.storageFailure().stream()).findFirst();
                throw new PreparationException(Reason.INCOMPLETE_REMOTE_INVENTORY,
                        "Remote inventory is incomplete; restoration archive preparation was refused", storageKind);
            }
            List<RemoteBackupEntry> exactMatches = inventory.entries().stream()
                    .filter(entry -> entry.path().equals(requested)).toList();
            if (exactMatches.isEmpty())
                throw new PreparationException(Reason.REMOTE_ARCHIVE_MISSING,
                        "The exact archive filename is not present in the configured remote inventory", Optional.empty());
            if (exactMatches.size() != 1)
                throw new PreparationException(Reason.OWNERSHIP_UNAVAILABLE,
                        "The exact remote archive identity is ambiguous", Optional.empty());

            RemoteBackupEntry selection = exactMatches.getFirst();
            if (selection.status() == RemoteBackupEntry.Status.UNMANAGED)
                throw new PreparationException(Reason.UNMANAGED_ARCHIVE,
                        "The remote archive has no trusted ownership record and cannot be prepared for restoration", Optional.empty());
            if (selection.status() == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY
                    || selection.status() == RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN
                    || selection.status() == RemoteBackupEntry.Status.ARCHIVE_METADATA_UNAVAILABLE
                    || selection.status() == RemoteBackupEntry.Status.INAPPROPRIATE_TARGET)
                throw new PreparationException(Reason.OWNERSHIP_UNAVAILABLE,
                        "Remote ownership or archive identity could not be established safely", Optional.empty());
            if (selection.status() == RemoteBackupEntry.Status.MISSING_ARCHIVE)
                throw new PreparationException(Reason.REMOTE_ARCHIVE_MISSING,
                        "The ownership record references a missing remote archive", Optional.empty());

            RemoteBackupDownloadResult download = new RemoteBackupDownloader(storage)
                    .download(REMOTE_DIRECTORY, selection, operationDirectory);
            if (download.status() != RemoteBackupDownloadResult.Status.DOWNLOADED) {
                throw new PreparationException(reasonFor(download.status()), safeDownloadFailure(download.status()),
                        download.storageFailure());
            }
            Path preparedPath = download.localArchive().orElseThrow();
            prepared = PreparedRestoreArchive.downloaded(preparedPath, operationDirectory, download);
        } catch (PreparationException failure) {
            operationFailure = failure;
        } catch (RuntimeException failure) {
            operationFailure = new PreparationException(Reason.STORAGE_OPERATION_FAILED,
                    "Remote archive preparation could not complete", Optional.empty());
        } catch (Error fatal) {
            try { storage.close(); }
            catch (Exception closeFailure) { fatal.addSuppressed(closeFailure); }
            try { deleteOwnedTree(operationDirectory); }
            catch (IOException | RuntimeException cleanupFailure) { fatal.addSuppressed(cleanupFailure); }
            throw fatal;
        }

        try {
            storage.close();
        } catch (Error fatal) {
            try {
                if (prepared != null) prepared.close();
                else deleteOwnedTree(operationDirectory);
            } catch (IOException | RuntimeException cleanupFailure) {
                fatal.addSuppressed(cleanupFailure);
            }
            throw fatal;
        } catch (StorageException | RuntimeException closeFailure) {
            Optional<StorageException.Kind> closeKind = closeFailure instanceof StorageException storageFailure
                    ? Optional.of(storageFailure.kind()) : Optional.empty();
            if (prepared != null) {
                try { prepared.close(); }
                catch (IOException cleanup) {
                    PreparationException failure = new PreparationException(Reason.STORAGE_CLOSE_FAILED,
                            "SMB storage cleanup failed and the prepared local archive could not be fully removed", closeKind);
                    failure.addSuppressed(cleanup);
                    cleanupAfterFailure(operationDirectory, failure);
                    throw failure;
                }
                throw new PreparationException(Reason.STORAGE_CLOSE_FAILED,
                        "SMB storage cleanup failed; the prepared local archive was discarded", closeKind);
            }
            if (operationFailure == null) {
                operationFailure = new PreparationException(Reason.STORAGE_CLOSE_FAILED,
                        "SMB storage cleanup failed before preparation completed", closeKind);
            } else {
                operationFailure.addSuppressed(new IOException("SMB storage cleanup also failed"
                        + closeKind.map(kind -> " (" + kind + ")").orElse("")));
            }
        }

        if (operationFailure != null) {
            cleanupAfterFailure(operationDirectory, operationFailure);
            throw operationFailure;
        }
        return Objects.requireNonNull(prepared);
    }

    private SmbConfiguration resolveConfiguration() throws PreparationException {
        SmbAddonSettings snapshot;
        try {
            snapshot = Objects.requireNonNull(settings.get(), "SMB settings snapshot");
            snapshot.directoryPath();
        } catch (RuntimeException invalid) {
            throw new PreparationException(Reason.INVALID_CONFIGURATION,
                    "SMB configuration could not be captured or contains an invalid remote directory", Optional.empty());
        }
        try {
            return snapshot.toSmbConfiguration(environment);
        } catch (IllegalStateException invalid) {
            if (invalid.getMessage() != null && invalid.getMessage().startsWith("SMB password is unavailable"))
                throw new PreparationException(Reason.MISSING_CREDENTIALS,
                        "SMB password is unavailable; set the configured password environment variable or configure smb.password", Optional.empty());
            throw new PreparationException(Reason.INVALID_CONFIGURATION,
                    "Configured SMB connection settings are invalid", Optional.empty());
        } catch (RuntimeException invalid) {
            throw new PreparationException(Reason.INVALID_CONFIGURATION,
                    "Unable to resolve configured SMB credentials or connection settings", Optional.empty());
        }
    }

    private Path createOperationDirectory() throws PreparationException {
        try {
            createSafeDirectories(stagingRoot);
            if (stagingRoot.getFileSystem().supportedFileAttributeViews().contains("posix"))
                return Files.createTempDirectory(stagingRoot, TEMP_PREFIX,
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            return Files.createTempDirectory(stagingRoot, TEMP_PREFIX);
        } catch (IOException | RuntimeException failure) {
            throw new PreparationException(Reason.STAGING_UNAVAILABLE,
                    "Trusted restoration staging is unavailable or contains a symbolic link", Optional.empty());
        }
    }

    private static LocalPathState inspectLocalPath(Path archive) throws PreparationException {
        Path current = archive.getRoot();
        if (current == null) throw new PreparationException(Reason.UNSAFE_LOCAL_ARCHIVE,
                "The local archive path is not absolute", Optional.empty());
        for (Path component : archive) {
            current = current.resolve(component);
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                return LocalPathState.MISSING;
            } catch (IOException | SecurityException inaccessible) {
                throw new PreparationException(Reason.LOCAL_ARCHIVE_UNAVAILABLE,
                        "The local archive path could not be inspected; remote fallback was refused", Optional.empty());
            }
            if (attributes.isSymbolicLink())
                throw new PreparationException(Reason.UNSAFE_LOCAL_ARCHIVE,
                        "The local archive path contains a symbolic link", Optional.empty());
            boolean finalComponent = current.equals(archive);
            if (!finalComponent && !attributes.isDirectory())
                throw new PreparationException(Reason.UNSAFE_LOCAL_ARCHIVE,
                        "A parent of the local archive is not a directory", Optional.empty());
            if (finalComponent && !attributes.isRegularFile())
                throw new PreparationException(Reason.UNSAFE_LOCAL_ARCHIVE,
                        "The existing local archive is not a regular file", Optional.empty());
        }
        return LocalPathState.PRESENT;
    }

    private static void createSafeDirectories(Path directory) throws IOException {
        Path current = directory.getRoot();
        if (current == null) throw new IOException("Staging root must be absolute");
        for (Path component : directory) {
            current = current.resolve(component);
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException missing) {
                try { Files.createDirectory(current); }
                catch (FileAlreadyExistsException raced) { /* Validate the path created by the competing operation. */ }
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            }
            if (attributes.isSymbolicLink() || !attributes.isDirectory())
                throw new IOException("Staging path contains a symbolic link or non-directory component");
        }
    }

    private static Reason reasonFor(RemoteBackupDownloadResult.Status status) {
        return switch (status) {
            case UNMANAGED_ARCHIVE -> Reason.UNMANAGED_ARCHIVE;
            case ARCHIVE_MISSING -> Reason.REMOTE_ARCHIVE_MISSING;
            case AMBIGUOUS_IDENTITY, OWNERSHIP_UNAVAILABLE, INVALID_SELECTION -> Reason.OWNERSHIP_UNAVAILABLE;
            case SIZE_MISMATCH, DIGEST_MISMATCH -> Reason.INTEGRITY_FAILURE;
            case ZIP_INVALID -> Reason.INVALID_REMOTE_ARCHIVE;
            default -> Reason.REMOTE_DOWNLOAD_FAILED;
        };
    }

    private static String safeDownloadFailure(RemoteBackupDownloadResult.Status status) {
        return switch (status) {
            case UNMANAGED_ARCHIVE -> "The remote archive has no valid ownership record";
            case ARCHIVE_MISSING -> "The selected remote archive is missing";
            case AMBIGUOUS_IDENTITY -> "The remote archive identity is ambiguous";
            case OWNERSHIP_UNAVAILABLE -> "Remote ownership could not be established safely";
            case SIZE_MISMATCH -> "Remote archive size does not match its ownership record";
            case DIGEST_MISMATCH -> "Remote archive SHA-256 does not match its ownership record";
            case ZIP_INVALID -> "The ownership-verified remote archive is not a valid ZIP";
            case INVALID_SELECTION -> "The exact remote archive selection is no longer valid";
            default -> "The verified remote archive download could not complete";
        };
    }

    private static void cleanupAfterFailure(Path ownedDirectory, PreparationException primary) throws PreparationException {
        try {
            deleteOwnedTree(ownedDirectory);
        } catch (IOException | SecurityException cleanup) {
            IOException reported = cleanup instanceof IOException io ? io : new IOException("Staging cleanup was denied", cleanup);
            if (primary != null) primary.addSuppressed(new IOException("Operation-owned staging remains at " + ownedDirectory, reported));
            else throw new PreparationException(Reason.STAGING_CLEANUP_FAILED,
                    "Operation-owned staging could not be removed at " + ownedDirectory, Optional.empty());
        }
    }

    private static void deleteOwnedTree(Path directory) throws IOException {
        if (directory == null) return;
        BasicFileAttributes directoryAttributes;
        try { directoryAttributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { return; }
        if (directoryAttributes.isSymbolicLink()) {
            Files.delete(directory);
            return;
        }
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private enum LocalPathState { PRESENT, MISSING }

    public enum Reason {
        UNSAFE_LOCAL_ARCHIVE, LOCAL_ARCHIVE_UNAVAILABLE, INVALID_LOCAL_ARCHIVE,
        INVALID_REMOTE_SELECTION, INVALID_CONFIGURATION, MISSING_CREDENTIALS, AUTHENTICATION_FAILED,
        STORAGE_CREATION_FAILED, STORAGE_OPERATION_FAILED, STORAGE_CLOSE_FAILED,
        INCOMPLETE_REMOTE_INVENTORY, REMOTE_ARCHIVE_MISSING, UNMANAGED_ARCHIVE,
        OWNERSHIP_UNAVAILABLE, INTEGRITY_FAILURE, INVALID_REMOTE_ARCHIVE,
        REMOTE_DOWNLOAD_FAILED, STAGING_UNAVAILABLE, STAGING_CLEANUP_FAILED
    }

    /** Safe, credential-free preparation failure. */
    public static final class PreparationException extends IOException {
        private final Reason reason;
        private final Optional<StorageException.Kind> storageKind;

        PreparationException(Reason reason, String message, Optional<StorageException.Kind> storageKind) {
            super(message);
            this.reason = Objects.requireNonNull(reason);
            this.storageKind = Objects.requireNonNull(storageKind);
        }

        public Reason reason() { return reason; }
        public Optional<StorageException.Kind> storageKind() { return storageKind; }
    }
}
