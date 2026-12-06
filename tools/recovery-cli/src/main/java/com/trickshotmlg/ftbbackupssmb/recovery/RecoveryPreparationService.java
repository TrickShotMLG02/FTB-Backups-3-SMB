package com.trickshotmlg.ftbbackupssmb.recovery;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupOperationResult;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;

/** Synchronously prepares a verified remote archive in a new, isolated recovery directory. */
public final class RecoveryPreparationService {
    private static final String STAGING_PREFIX = ".ftbbackupssmb-prepare-";
    private static final long MINIMUM_SPACE_ALLOWANCE = 16L * 1024 * 1024;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final DateTimeFormatter DIRECTORY_TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssSSS'Z'")
            .withZone(ZoneOffset.UTC);

    private final java.util.function.Function<Path, RemoteBackupAdministration> administrationFactory;
    private final String utilityVersion;
    private final Clock clock;
    private final SpaceProbe spaceProbe;
    private final ArchiveExtractor extractor;

    public RecoveryPreparationService(java.util.function.Function<Path, RemoteBackupAdministration> administrationFactory,
                                      String utilityVersion) {
        this(administrationFactory, utilityVersion, Clock.systemUTC(), path -> Files.getFileStore(path).getUsableSpace(),
                RecoveryPreparationService::extractValidatedArchive);
    }

    RecoveryPreparationService(java.util.function.Function<Path, RemoteBackupAdministration> administrationFactory,
                               String utilityVersion, Clock clock,
                               SpaceProbe spaceProbe, ArchiveExtractor extractor) {
        this.administrationFactory = Objects.requireNonNull(administrationFactory);
        this.utilityVersion = Objects.requireNonNull(utilityVersion);
        this.clock = Objects.requireNonNull(clock);
        this.spaceProbe = Objects.requireNonNull(spaceProbe);
        this.extractor = Objects.requireNonNull(extractor);
    }

    /**
     * Downloads an exact managed archive and extracts its complete tree into a new output child. If supplied, a
     * known server root is rejected as the output parent to avoid preparing recovery data inside the installation.
     */
    public PreparedRecovery prepare(String archiveFilename, Path requestedOutputParent,
                                   Optional<Path> knownServerRoot) throws PreparationException {
        Objects.requireNonNull(knownServerRoot);
        if (!validArchiveFilename(archiveFilename))
            throw failure(RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION, "Archive must be an exact safe ZIP filename.");

        Path outputParent;
        try {
            outputParent = validateOutputParent(requestedOutputParent);
        } catch (IOException | RuntimeException invalidParent) {
            throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                    "Output parent must be an existing accessible directory with no symbolic links in its path.");
        }
        try {
            if (knownServerRoot.isPresent()
                    && outputParent.toRealPath().startsWith(knownServerRoot.orElseThrow().toAbsolutePath().normalize().toRealPath()))
                throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                        "Recovery output must be outside the known Minecraft server directory.");
        } catch (IOException | SecurityException pathFailure) {
            throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                    "Known server and output paths could not be resolved safely.");
        }

        Path staging = null;
        Path recovery = null;
        RemoteBackupDownloadResult download = null;
        try {
            validateOutputParent(outputParent);
            staging = Files.createTempDirectory(outputParent, STAGING_PREFIX);
            Path downloadDirectory = staging.resolve("download");
            RemoteBackupAdministration administration = Objects.requireNonNull(administrationFactory.apply(downloadDirectory));
            RemoteBackupOperationResult<RemoteBackupDownloadResult> operation =
                    administration.execute(RemoteBackupAdministration.download(archiveFilename));

            if (operation.failure().isPresent()) {
                PreparationException primary = remoteFailure(operation.failure().orElseThrow());
                if (operation.closeFailure().isPresent())
                    primary = primary.withCleanup("SMB storage cleanup also failed after the remote operation.");
                throw primary;
            }
            if (operation.value().isEmpty())
                throw failure(RecoveryExitCode.STORAGE_FAILURE, "The remote download returned no result.");
            download = operation.value().orElseThrow();
            if (operation.closeFailure().isPresent())
                throw failure(RecoveryExitCode.CLEANUP_FAILURE,
                        "SMB storage cleanup failed; extraction was not started.");
            if (download.status() != RemoteBackupDownloadResult.Status.DOWNLOADED)
                throw downloadFailure(download);
            if (download.remainingTemporaryFile().isPresent())
                throw failure(RecoveryExitCode.CLEANUP_FAILURE,
                        "A temporary download file remains after verified publication; extraction was not started.");

            Path archive = download.localArchive().orElseThrow(() ->
                    failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                            "Verified download result did not identify its staged archive."));
            if (!download.zipValidated() || download.validatedUncompressedBytes().isEmpty()
                    || download.recordedCompletedAt().isEmpty())
                throw failure(RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE,
                        "The download did not provide the validated archive metadata required for recovery.");

            long uncompressedBytes = download.validatedUncompressedBytes().getAsLong();
            verifyAvailableSpace(outputParent, uncompressedBytes);
            recovery = createRecoveryDirectory(outputParent, archiveFilename);
            Path contents = recovery.resolve("contents");
            Files.createDirectory(contents);
            ArchiveResult extracted = extractor.extract(archive, contents, ExtractionLimits.defaults(), null);

            try {
                cleanupStaging(staging, download);
            } catch (IOException | SecurityException cleanupFailure) {
                throw failure(RecoveryExitCode.CLEANUP_FAILURE,
                        "Verified archive was extracted, but its private temporary staging could not be cleaned; recovery was not marked ready.");
            }
            staging = null;

            RecoveryStructureInspector.Inspection inspection = RecoveryStructureInspector.inspect(contents);
            Instant preparedAt = clock.instant();
            RecoveryManifest manifest = new RecoveryManifest(2, utilityVersion, archiveFilename,
                    download.ownerId().orElseThrow(), download.recordedCompletedAt().orElseThrow().toString(),
                    download.transferredBytes().orElseThrow(), download.actualSha256().orElseThrow(), preparedAt.toString(),
                    "contents", true, extracted.files(), extracted.directories(), extracted.uncompressedBytes(),
                    inspection.outcome().name(), inspection.candidatePaths(), inspection.candidateCount(),
                    inspection.candidatePathsTruncated(), inspection.additionalTopLevelContents(),
                    inspection.additionalTopLevelCount(), inspection.additionalContentsTruncated(),
                    inspection.inspectionComplete(), inspection.inspectedEntries(), false, false);
            writeNewFile(recovery.resolve("recovery-manifest.json"), JSON.toJson(manifest));
            Files.createFile(recovery.resolve("READY"));
            return new PreparedRecovery(archiveFilename, recovery, contents, download.transferredBytes().orElseThrow(),
                    download.actualSha256().orElseThrow(), extracted, inspection, preparedAt);
        } catch (PreparationException primary) {
            throw cleanFailure(primary, recovery, staging, download);
        } catch (IOException | RuntimeException localFailure) {
            PreparationException primary = failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                    "Local recovery preparation or extraction failed.");
            throw cleanFailure(primary, recovery, staging, download);
        }
    }

    private void verifyAvailableSpace(Path outputParent, long uncompressedBytes) throws PreparationException {
        long allowance = Math.max(MINIMUM_SPACE_ALLOWANCE, uncompressedBytes / 20);
        long required;
        try { required = Math.addExact(uncompressedBytes, allowance); }
        catch (ArithmeticException overflow) {
            throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                    "Validated archive size exceeds safe local space calculations.");
        }
        try {
            // The verified ZIP already occupies this same output filesystem; usable space is checked after download.
            if (spaceProbe.available(outputParent) < required)
                throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                        "Insufficient available space for validated uncompressed data plus a safety allowance; the estimate is not a guarantee.");
        } catch (IOException | SecurityException unavailable) {
            throw failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE,
                    "Available local filesystem space could not be checked safely.");
        }
    }

    private static Path validateOutputParent(Path requested) throws IOException {
        if (requested == null) throw new IOException("Output path is missing");
        Path parent = requested.toAbsolutePath().normalize();
        Path root = parent.getRoot();
        if (root == null) throw new IOException("Output path must be absolute");
        Path current = root;
        for (Path component : parent) {
            current = current.resolve(component);
            BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || !attributes.isDirectory()) throw new IOException("Unsafe output path");
        }
        if (!Files.isReadable(parent) || !Files.isWritable(parent)) throw new IOException("Output parent is not accessible");
        return parent;
    }

    private Path createRecoveryDirectory(Path outputParent, String archiveFilename) throws IOException {
        String base = archiveFilename.substring(0, archiveFilename.length() - 4);
        base = base.substring(0, Math.min(base.length(), 72)).replace(' ', '-');
        if (base.isEmpty()) base = "backup";
        String prefix = "ftbbackupssmb-recovery-" + DIRECTORY_TIME.format(clock.instant()) + "-" + base + "-";
        for (int attempt = 0; attempt < 8; attempt++) {
            Path candidate = outputParent.resolve(prefix + UUID.randomUUID().toString().substring(0, 8));
            try { return Files.createDirectory(candidate); }
            catch (FileAlreadyExistsException collision) { /* Retry with a new UUID. */ }
        }
        throw new IOException("Unable to reserve a unique recovery directory");
    }

    private static void writeNewFile(Path path, String content) throws IOException {
        try (var output = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS)) {
            output.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static ArchiveResult extractValidatedArchive(Path archive, Path destination, ExtractionLimits limits,
                                                          Consumer<ArchiveProgress> progress) throws IOException {
        try (InputStream input = Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)) {
            // RemoteBackupDownloader already fully validated the central directory and CRCs. The streaming
            // extraction still applies path, duplicate, symlink, entry-count and actual-byte limits.
            return ZipArchives.extract(input, destination, false, limits, progress);
        }
    }

    private static void cleanupStaging(Path staging, RemoteBackupDownloadResult download) throws IOException {
        if (staging == null) return;
        Path downloadDirectory = staging.resolve("download");
        requireOwnedDirectory(staging);
        if (Files.exists(downloadDirectory, LinkOption.NOFOLLOW_LINKS)) requireOwnedDirectory(downloadDirectory);
        for (Optional<Path> candidate : List.of(download.localArchive(), download.remainingTemporaryFile())) {
            if (candidate.isEmpty()) continue;
            Path file = candidate.orElseThrow().toAbsolutePath().normalize();
            if (!downloadDirectory.equals(file.getParent()))
                throw new IOException("Staged archive cleanup path did not remain inside operation staging");
            deleteOwnedFile(file);
        }
        deleteOwnedDirectoryIfEmpty(downloadDirectory);
        deleteOwnedDirectoryIfEmpty(staging);
    }

    private static void cleanupEmptyStaging(Path staging) throws IOException {
        if (staging == null) return;
        requireOwnedDirectory(staging);
        Path downloadDirectory = staging.resolve("download");
        if (Files.exists(downloadDirectory, LinkOption.NOFOLLOW_LINKS)) requireOwnedDirectory(downloadDirectory);
        deleteOwnedDirectoryIfEmpty(downloadDirectory);
        deleteOwnedDirectoryIfEmpty(staging);
    }

    private static void requireOwnedDirectory(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isDirectory() || attributes.isSymbolicLink())
            throw new IOException("Operation-owned staging directory changed type");
    }

    private static void deleteOwnedFile(Path path) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isDirectory() && !attributes.isSymbolicLink())
                throw new IOException("Expected operation-owned staging file");
            Files.delete(path);
        } catch (NoSuchFileException absent) { /* Already removed. */ }
    }

    private static void deleteOwnedDirectoryIfEmpty(Path path) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink()) { Files.delete(path); return; }
            if (!attributes.isDirectory()) throw new IOException("Operation staging path changed type");
            Files.delete(path); // Deliberately fails rather than recursively deleting unrecognized entries.
        } catch (NoSuchFileException absent) { /* Already removed. */ }
    }

    private static PreparationException cleanFailure(PreparationException primary, Path recovery, Path staging,
                                                       RemoteBackupDownloadResult download) {
        List<String> cleanupWarnings = new ArrayList<>();
        try { deleteOwnedTree(recovery); }
        catch (IOException | SecurityException cleanup) { cleanupWarnings.add("incomplete recovery directory remains at " + recovery); }
        try {
            if (download == null) cleanupEmptyStaging(staging);
            else cleanupStaging(staging, download);
        } catch (IOException | SecurityException cleanup) { cleanupWarnings.add("operation staging remains at " + staging); }
        return cleanupWarnings.isEmpty() ? primary : primary.withCleanup(String.join("; ", cleanupWarnings));
    }

    private static void deleteOwnedTree(Path directory) throws IOException {
        if (directory == null) return;
        BasicFileAttributes attributes;
        try { attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException absent) { return; }
        if (attributes.isSymbolicLink()) { Files.delete(directory); return; }
        if (!attributes.isDirectory()) throw new IOException("Recovery output changed type");
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override public java.nio.file.FileVisitResult visitFile(Path file, BasicFileAttributes fileAttributes) throws IOException {
                Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
            @Override public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.delete(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean validArchiveFilename(String filename) {
        if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".zip") || filename.endsWith(".part")) return false;
        try {
            RemotePath path = RemotePath.of(filename);
            if (path.segments().size() != 1 || !path.toString().equals(filename)) return false;
            ManagedBackup.validateArchivePath(path);
            return true;
        } catch (IllegalArgumentException unsafe) { return false; }
    }

    private static PreparationException remoteFailure(RemoteBackupOperationResult.Failure failure) {
        if (failure.storageKind().filter(kind -> kind == StorageException.Kind.AUTHENTICATION_FAILED).isPresent()
                || failure.kind() == RemoteBackupOperationResult.FailureKind.MISSING_CREDENTIALS
                || failure.kind() == RemoteBackupOperationResult.FailureKind.AUTHENTICATION_FAILED)
            return failure(RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION, failure.message());
        return switch (failure.kind()) {
            case INVALID_CONFIGURATION -> failure(RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION, failure.message());
            case INVALID_SELECTION -> failure(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, failure.message());
            case ARCHIVE_NOT_FOUND -> failure(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, failure.message());
            case STORAGE_CLOSE_FAILED -> failure(RecoveryExitCode.CLEANUP_FAILURE, failure.message());
            case STORAGE_CREATION_FAILED, STORAGE_OPERATION_FAILED, UNEXPECTED -> failure(RecoveryExitCode.STORAGE_FAILURE, failure.message());
            case MISSING_CREDENTIALS, AUTHENTICATION_FAILED -> failure(RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION, failure.message());
        };
    }

    private static PreparationException downloadFailure(RemoteBackupDownloadResult result) {
        String message = switch (result.status()) {
            case INVALID_SELECTION -> "The exact remote archive selection is invalid or stale.";
            case ARCHIVE_MISSING -> "The selected remote archive is missing.";
            case UNMANAGED_ARCHIVE -> "The selected archive has no valid managed ownership record.";
            case OWNERSHIP_UNAVAILABLE, AMBIGUOUS_IDENTITY -> "Unambiguous managed ownership could not be established.";
            case SIZE_MISMATCH -> "Downloaded byte count does not match the recorded size.";
            case DIGEST_MISMATCH -> "Downloaded SHA-256 does not match the ownership record.";
            case ZIP_INVALID -> "The ownership-verified archive failed ZIP validation.";
            case DESTINATION_INVALID, DESTINATION_EXISTS, FINALIZATION_FAILED -> "The private staged archive could not be safely finalized.";
            case TRANSFER_FAILED -> "Remote archive transfer failed.";
            case DOWNLOADED -> "The managed archive was downloaded.";
        };
        if (result.storageFailure().filter(kind -> kind == StorageException.Kind.AUTHENTICATION_FAILED).isPresent())
            return failure(RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION, "SMB authentication failed; check the configured username and password.");
        return switch (result.status()) {
            case INVALID_SELECTION -> failure(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, message);
            case ARCHIVE_MISSING, UNMANAGED_ARCHIVE, OWNERSHIP_UNAVAILABLE, AMBIGUOUS_IDENTITY ->
                    failure(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, message);
            case SIZE_MISMATCH, DIGEST_MISMATCH, ZIP_INVALID -> failure(RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE, message);
            case DESTINATION_INVALID, DESTINATION_EXISTS, FINALIZATION_FAILED ->
                    failure(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, message);
            case TRANSFER_FAILED -> failure(RecoveryExitCode.STORAGE_FAILURE, message);
            case DOWNLOADED -> failure(RecoveryExitCode.SUCCESS, message);
        };
    }

    private static PreparationException failure(RecoveryExitCode exitCode, String message) {
        return new PreparationException(exitCode, message, Optional.empty());
    }

    public record PreparedRecovery(String archiveFilename, Path recoveryDirectory, Path contentsDirectory,
                                   long verifiedArchiveBytes, String verifiedSha256, ArchiveResult extraction,
                                   RecoveryStructureInspector.Inspection structuralInspection, Instant preparedAt) { }

    /** Credential-free source and extraction summary. It does not authenticate or validate extracted files. */
    private record RecoveryManifest(int formatVersion, String utilityVersion, String sourceArchiveFilename,
                                    String ownerId, String recordedBackupCompletedAt, long verifiedArchiveBytes,
                                    String verifiedSha256, String preparedAt, String extractedContents,
                                    boolean sourceZipValidated, long extractedFiles, long extractedDirectories,
                                    long extractedBytes, String structuralInspectionOutcome,
                                    List<String> worldRootCandidates, long worldRootCandidateCount,
                                    boolean worldRootCandidatesTruncated, List<String> additionalTopLevelContents,
                                    long additionalTopLevelContentsCount, boolean additionalContentsTruncated,
                                    boolean structuralInspectionComplete, long inspectedFilesystemEntries,
                                    boolean worldLoadabilityTested, boolean activationPerformed) { }

    @FunctionalInterface interface SpaceProbe { long available(Path directory) throws IOException; }
    @FunctionalInterface interface ArchiveExtractor {
        ArchiveResult extract(Path archive, Path destination, ExtractionLimits limits,
                              Consumer<ArchiveProgress> progress) throws IOException;
    }

    public static final class PreparationException extends Exception {
        private final RecoveryExitCode exitCode;
        private final Optional<String> cleanupWarning;
        private PreparationException(RecoveryExitCode exitCode, String message, Optional<String> cleanupWarning) {
            super(message);
            this.exitCode = Objects.requireNonNull(exitCode);
            this.cleanupWarning = Objects.requireNonNull(cleanupWarning);
        }
        public RecoveryExitCode exitCode() { return exitCode; }
        public Optional<String> cleanupWarning() { return cleanupWarning; }
        private PreparationException withCleanup(String warning) {
            return new PreparationException(exitCode, getMessage(), Optional.of(warning));
        }
    }
}
