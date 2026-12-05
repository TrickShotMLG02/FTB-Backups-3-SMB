package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloader;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventory;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerifier;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.FileAlreadyExistsException;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shared FTB-facing orchestration for read-only inventory, exact-name inspection, managed verification and verified
 * downloads. Each execution captures immutable SMB settings, resolves credentials on the execution thread, creates
 * and closes its own Storage, and delegates archive policy to {@code common:backup}. Invalid optional retention
 * settings do not participate in these operations.
 *
 * <p>The configured download directory is trusted server-local state. It must remain outside normal backup inputs
 * to avoid adding downloaded archives back into future backups. Downloads are never extracted or added to FTB's
 * local index. This type does not schedule Minecraft callbacks; callers receive results on the executing thread.
 */
public final class RemoteBackupAdministration {
    private final Supplier<SmbAddonSettings> settings;
    private final Function<String, String> environment;
    private final SmbArchivalWorkflow.StorageFactory storageFactory;
    private final Path downloadDirectory;

    public RemoteBackupAdministration(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                                      SmbArchivalWorkflow.StorageFactory storageFactory, Path downloadDirectory) {
        this.settings = Objects.requireNonNull(settings);
        this.environment = Objects.requireNonNull(environment);
        this.storageFactory = Objects.requireNonNull(storageFactory);
        this.downloadDirectory = Objects.requireNonNull(downloadDirectory).toAbsolutePath().normalize();
    }

    public static Request<RemoteBackupInventoryResult> inventory() { return new Request<>(Kind.INVENTORY, null); }
    public static Request<RemoteBackupInspection> inspect(String exactArchiveFilename) {
        return new Request<>(Kind.INSPECT, Objects.requireNonNull(exactArchiveFilename));
    }
    public static Request<RemoteBackupVerificationResult> verify(String exactArchiveFilename) {
        return new Request<>(Kind.VERIFY, Objects.requireNonNull(exactArchiveFilename));
    }
    public static Request<RemoteBackupDownloadResult> download(String exactArchiveFilename) {
        return new Request<>(Kind.DOWNLOAD, Objects.requireNonNull(exactArchiveFilename));
    }

    /** Executes synchronously for non-Minecraft callers. Minecraft command adapters should use the async manager. */
    public <T> RemoteBackupOperationResult<T> execute(Request<T> request) {
        return execute(prepare(request));
    }

    <T> Prepared<T> prepare(Request<T> request) {
        Objects.requireNonNull(request);
        if (request.archiveFilename != null) {
            try { validateArchiveFilename(request.archiveFilename); }
            catch (OperationProblem invalidSelection) {
                return new Prepared<>(request, null, null, downloadDirectory, invalidSelection.failure);
            }
        }
        try {
            SmbAddonSettings snapshot = Objects.requireNonNull(settings.get(), "SMB settings snapshot");
            // SmbStorage is created with the configured directory as its root, matching SmbArchivalWorkflow.
            snapshot.directoryPath();
            RemotePath directory = RemotePath.of("");
            return new Prepared<>(request, snapshot, directory, downloadDirectory, null);
        } catch (RuntimeException invalid) {
            return new Prepared<>(request, null, null, downloadDirectory,
                    new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.INVALID_CONFIGURATION,
                            "SMB configuration could not be captured or contains an invalid remote directory", Optional.empty()));
        }
    }

    <T> RemoteBackupOperationResult<T> execute(Prepared<T> prepared) {
        if (prepared.captureFailure != null) return failed(prepared.captureFailure);
        SmbConfiguration connection;
        try {
            connection = prepared.settings.toSmbConfiguration(environment);
        } catch (IllegalStateException invalid) {
            String message = invalid.getMessage();
            if (message != null && message.startsWith("SMB password is unavailable"))
                return failed(new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.MISSING_CREDENTIALS,
                        "SMB password is unavailable; set the configured password environment variable or configure smb.password",
                        Optional.empty()));
            return failed(new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.INVALID_CONFIGURATION,
                    "SMB connection configuration is invalid; check the configured host, share, username, directory and timeouts",
                    Optional.empty()));
        } catch (RuntimeException resolutionFailure) {
            return failed(new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.INVALID_CONFIGURATION,
                    "Unable to resolve configured SMB credentials or connection settings", Optional.empty()));
        }

        if (prepared.request.kind == Kind.DOWNLOAD) {
            try {
                ensureDownloadDirectory(prepared.downloadDirectory);
            } catch (IOException | SecurityException directoryFailure) {
                return failed(new RemoteBackupOperationResult.Failure(
                        RemoteBackupOperationResult.FailureKind.INVALID_CONFIGURATION,
                        "The configured remote backup download directory is unavailable or contains a symbolic link",
                        Optional.empty()));
            }
        }

        Storage storage;
        try { storage = storageFactory.open(connection); }
        catch (StorageException openFailure) {
            RemoteBackupOperationResult.Failure failure = storageFailure(openFailure,
                    RemoteBackupOperationResult.FailureKind.STORAGE_CREATION_FAILED);
            return failed(failure);
        } catch (RuntimeException openFailure) {
            return failed(new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.STORAGE_CREATION_FAILED,
                    "Unable to create the SMB storage connection", Optional.empty()));
        }

        RemoteBackupOperationResult<T> result = failed(new RemoteBackupOperationResult.Failure(
                RemoteBackupOperationResult.FailureKind.UNEXPECTED,
                "Remote administrator operation could not complete", Optional.empty()));
        try (Storage ownedStorage = storage) {
            try {
                DomainValue<T> domain = run(prepared, ownedStorage);
                result = new RemoteBackupOperationResult<>(domain.successful
                        ? RemoteBackupOperationResult.Outcome.SUCCESS : RemoteBackupOperationResult.Outcome.DOMAIN_UNSUCCESSFUL,
                        Optional.of(domain.value), Optional.empty(), Optional.empty());
            } catch (OperationProblem problem) {
                result = failed(problem.failure);
            } catch (Exception operationFailure) {
                if (operationFailure instanceof InterruptedException) Thread.currentThread().interrupt();
                result = failed(new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.STORAGE_OPERATION_FAILED,
                        "Remote administrator operation could not complete (" + operationFailure.getClass().getSimpleName() + ")",
                        storageKind(operationFailure)));
            }
        } catch (Exception closeFailure) {
            if (closeFailure instanceof InterruptedException) Thread.currentThread().interrupt();
            RemoteBackupOperationResult.Failure cleanup = storageFailure(closeFailure,
                    RemoteBackupOperationResult.FailureKind.STORAGE_CLOSE_FAILED);
            if (result.value().isPresent()) {
                result = new RemoteBackupOperationResult<>(RemoteBackupOperationResult.Outcome.RESOURCE_CLEANUP_FAILED,
                        result.value(), result.failure(), Optional.of(cleanup));
            } else {
                result = new RemoteBackupOperationResult<>(RemoteBackupOperationResult.Outcome.EXECUTION_FAILED,
                        Optional.empty(), result.failure(), Optional.of(cleanup));
            }
        }
        return result;
    }

    private <T> DomainValue<T> run(Prepared<T> prepared, Storage storage) throws Exception {
        Object value;
        boolean successful;
        switch (prepared.request.kind) {
            case INVENTORY -> {
                RemoteBackupInventoryResult inventory = new RemoteBackupInventory(storage).scan(prepared.directory);
                value = inventory;
                successful = inventory.complete();
            }
            case INSPECT -> {
                validateArchiveFilename(prepared.request.archiveFilename);
                RemoteBackupInventoryResult inventory = new RemoteBackupInventory(storage).scan(prepared.directory);
                Optional<RemoteBackupEntry> entry = findExact(inventory, prepared.directory, prepared.request.archiveFilename);
                value = new RemoteBackupInspection(entry, inventory.complete(), inventory.diagnostics());
                successful = inventory.complete() && entry.isPresent();
            }
            case VERIFY -> {
                RemoteBackupEntry entry = select(prepared, storage);
                RemoteBackupVerificationResult verified = new RemoteBackupVerifier(storage).verify(prepared.directory, entry);
                value = verified;
                successful = verified.status() == RemoteBackupVerificationResult.Status.VERIFIED;
            }
            case DOWNLOAD -> {
                RemoteBackupEntry entry = select(prepared, storage);
                RemoteBackupDownloadResult downloaded = new RemoteBackupDownloader(storage)
                        .download(prepared.directory, entry, prepared.downloadDirectory);
                value = downloaded;
                successful = downloaded.status() == RemoteBackupDownloadResult.Status.DOWNLOADED;
            }
            default -> throw new AssertionError(prepared.request.kind);
        }
        @SuppressWarnings("unchecked") T typed = (T) value;
        return new DomainValue<>(typed, successful);
    }

    private static RemoteBackupEntry select(Prepared<?> prepared, Storage storage) throws OperationProblem {
        String filename = prepared.request.archiveFilename;
        validateArchiveFilename(filename);
        RemoteBackupInventoryResult inventory = new RemoteBackupInventory(storage).scan(prepared.directory);
        if (!inventory.complete()) {
            throw new OperationProblem(new RemoteBackupOperationResult.Failure(
                    RemoteBackupOperationResult.FailureKind.STORAGE_OPERATION_FAILED,
                    "Remote ownership inventory is incomplete; verification or download was not started", firstStorageKind(inventory)));
        }
        return findExact(inventory, prepared.directory, filename).orElseThrow(() -> new OperationProblem(
                new RemoteBackupOperationResult.Failure(RemoteBackupOperationResult.FailureKind.ARCHIVE_NOT_FOUND,
                        "The exact archive filename is not present in the configured remote inventory", Optional.empty())));
    }

    private static void validateArchiveFilename(String filename) throws OperationProblem {
        try {
            RemotePath leaf = RemotePath.of(filename);
            if (leaf.segments().size() != 1 || !leaf.toString().equals(filename)
                    || !filename.toLowerCase(Locale.ROOT).endsWith(".zip") || filename.endsWith(".part"))
                throw new IllegalArgumentException();
            ManagedBackup.validateArchivePath(leaf);
        } catch (IllegalArgumentException unsafe) {
            throw new OperationProblem(new RemoteBackupOperationResult.Failure(
                    RemoteBackupOperationResult.FailureKind.INVALID_SELECTION,
                    "Select an exact safe ZIP filename from the remote inventory", Optional.empty()));
        }
    }

    private static Optional<RemoteBackupEntry> findExact(RemoteBackupInventoryResult inventory, RemotePath directory, String filename) {
        if (filename == null) return Optional.empty();
        RemotePath requested;
        try { requested = directory.resolve(filename); }
        catch (IllegalArgumentException unsafe) { return Optional.empty(); }
        return inventory.entries().stream().filter(entry -> entry.path().equals(requested)).findFirst();
    }

    private static Optional<StorageException.Kind> firstStorageKind(RemoteBackupInventoryResult inventory) {
        return inventory.diagnostics().stream().flatMap(diagnostic -> diagnostic.storageFailure().stream()).findFirst();
    }

    private static Optional<StorageException.Kind> storageKind(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof StorageException storageFailure) return Optional.of(storageFailure.kind());
        return Optional.empty();
    }

    /** Creates only the configured destination path, on the operation thread, refusing symbolic links in its path. */
    private static void ensureDownloadDirectory(Path directory) throws IOException {
        Path current = directory.getRoot();
        if (current == null) throw new IOException("Download directory must be absolute");
        for (Path component : directory) {
            current = current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unsafe download directory component");
            } else {
                try { Files.createDirectory(current); }
                catch (FileAlreadyExistsException raced) {
                    if (Files.isSymbolicLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) throw raced;
                }
            }
        }
    }

    private static RemoteBackupOperationResult.Failure storageFailure(Exception failure,
            RemoteBackupOperationResult.FailureKind fallback) {
        Optional<StorageException.Kind> kind = storageKind(failure);
        RemoteBackupOperationResult.FailureKind classified = kind.filter(k -> k == StorageException.Kind.AUTHENTICATION_FAILED)
                .isPresent() ? RemoteBackupOperationResult.FailureKind.AUTHENTICATION_FAILED : fallback;
        String message = classified == RemoteBackupOperationResult.FailureKind.AUTHENTICATION_FAILED
                ? "SMB authentication failed; check the configured username and password"
                : fallback == RemoteBackupOperationResult.FailureKind.STORAGE_CLOSE_FAILED
                ? "SMB storage cleanup failed after the operation completed"
                : "SMB storage operation failed";
        return new RemoteBackupOperationResult.Failure(classified, message, kind);
    }

    private static <T> RemoteBackupOperationResult<T> failed(RemoteBackupOperationResult.Failure failure) {
        return new RemoteBackupOperationResult<>(RemoteBackupOperationResult.Outcome.EXECUTION_FAILED,
                Optional.empty(), Optional.of(failure), Optional.empty());
    }

    public enum Kind { INVENTORY, INSPECT, VERIFY, DOWNLOAD }

    /** Typed operation request. Filename-based requests accept only an exact leaf name, never a remote path. */
    public static final class Request<T> {
        private final Kind kind;
        private final String archiveFilename;
        private Request(Kind kind, String archiveFilename) { this.kind = kind; this.archiveFilename = archiveFilename; }
        public Kind operation() { return kind; }
        public Optional<String> archiveFilename() { return Optional.ofNullable(archiveFilename); }
    }

    static final class Prepared<T> {
        private final Request<T> request;
        private final SmbAddonSettings settings;
        private final RemotePath directory;
        private final Path downloadDirectory;
        private final RemoteBackupOperationResult.Failure captureFailure;
        private Prepared(Request<T> request, SmbAddonSettings settings, RemotePath directory, Path downloadDirectory,
                         RemoteBackupOperationResult.Failure captureFailure) {
            this.request = request; this.settings = settings; this.directory = directory;
            this.downloadDirectory = downloadDirectory; this.captureFailure = captureFailure;
        }
        RemoteBackupAdministration.Kind kind() { return request.operation(); }
        Optional<String> archiveFilename() { return request.archiveFilename(); }
    }

    private record DomainValue<T>(T value, boolean successful) { }
    private static final class OperationProblem extends Exception {
        final RemoteBackupOperationResult.Failure failure;
        OperationProblem(RemoteBackupOperationResult.Failure failure) { this.failure = failure; }
    }
}
