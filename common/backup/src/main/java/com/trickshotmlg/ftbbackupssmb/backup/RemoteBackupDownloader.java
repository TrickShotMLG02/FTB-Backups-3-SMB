package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.storage.*;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Downloads only currently managed archives. It borrows storage, reads the remote archive once while copying and
 * hashing it, then validates the staged ZIP before publishing a local hard link without replacing an existing path.
 * The destination directory must be administrator-controlled and already exist. Filesystems without hard-link
 * support fail conservatively. Cooperating publication and retention in this remote namespace wait for the transfer;
 * external SMB writers and hostile local directory changes are not locked. A successful download is not a restore.
 */
public final class RemoteBackupDownloader {
    private static final String TEMP_PREFIX = ".ftbbackupssmb-download-";
    private final Storage storage;
    private final Clock clock;

    public RemoteBackupDownloader(Storage storage) { this(storage, Clock.systemUTC()); }

    /** Clock injection makes result timestamps deterministic in tests. */
    public RemoteBackupDownloader(Storage storage, Clock clock) {
        this.storage = Objects.requireNonNull(storage);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Revalidates the selected managed archive and downloads it as a safely named direct child of the destination. */
    public RemoteBackupDownloadResult download(RemotePath archiveDirectory, RemoteBackupEntry selection,
                                               Path destinationDirectory) {
        Objects.requireNonNull(archiveDirectory);
        Objects.requireNonNull(selection);
        Objects.requireNonNull(destinationDirectory);
        Path directory;
        try {
            directory = destinationDirectory.toAbsolutePath().normalize();
            BasicFileAttributes attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isDirectory() || attributes.isSymbolicLink())
                return failure(selection.path(), null, RemoteBackupDownloadResult.Status.DESTINATION_INVALID,
                        "Destination must be an existing non-symbolic-link directory", Optional.empty(), null, OptionalLong.empty(), Optional.empty(), null);
        } catch (IOException | RuntimeException failure) {
            return failure(selection.path(), null, RemoteBackupDownloadResult.Status.DESTINATION_INVALID,
                    "Unable to access destination directory: " + failure.getMessage(), Optional.empty(), null, OptionalLong.empty(), Optional.empty(), null);
        }

        RemoteBackupSelectionValidator.Selection validated;
        Path finalPath;
        Path temporary = null;
        RemoteFileDigest copied = null;
        OptionalLong failedBytes = OptionalLong.empty();
        RemoteBackupDownloadResult failedResult = null;
        synchronized (BackupNamespaceLock.lockFor(archiveDirectory)) {
            RemoteBackupSelectionValidator.Check check = RemoteBackupSelectionValidator.validate(storage, archiveDirectory, selection);
            if (!check.valid()) return fromFailure(check.failure(), null, OptionalLong.empty(), Optional.empty(), null);
            validated = check.selection();
            finalPath = directory.resolve(validated.filename()).normalize();
            if (!directory.equals(finalPath.getParent()))
                return failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.INVALID_SELECTION,
                        "Validated remote filename is not a direct local child", Optional.empty(), null, OptionalLong.empty(), Optional.empty(), null);
            if (existsWithoutFollowing(finalPath))
                return failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.DESTINATION_EXISTS,
                        "Destination archive already exists", Optional.empty(), null, OptionalLong.empty(), Optional.empty(), null);

            try {
                temporary = Files.createTempFile(directory, TEMP_PREFIX, ".part");
                try (OutputStream output = Files.newOutputStream(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        copied = RemoteFileDigest.copyTo(storage, validated.remotePath(), output, validated.ownership().size());
                    } catch (RemoteFileDigest.TransferFailure transferFailure) {
                        failedBytes = transferFailure.bytesRead();
                        failedResult = transferFailure(validated, transferFailure);
                    }
                }
            } catch (IOException | RuntimeException failure) {
                if (copied == null && failedResult == null) {
                    failedResult = failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.TRANSFER_FAILED,
                            "Unable to create, write or close the staged archive: " + failure.getMessage(), storageFailure(failure),
                            null, failedBytes, Optional.empty(), null);
                } else if (failedResult == null) {
                    failedResult = failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.TRANSFER_FAILED,
                            "Unable to close the staged archive: " + failure.getMessage(), storageFailure(failure),
                            null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null);
                }
            }
            if (failedResult == null && copied.bytesRead() != validated.ownership().size())
                failedResult = failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.SIZE_MISMATCH,
                        "Transferred byte count does not match the ownership record", Optional.empty(),
                        null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null);
            if (failedResult == null && !copied.sha256().equals(validated.ownership().sha256()))
                failedResult = failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.DIGEST_MISMATCH,
                        "Transferred SHA-256 does not match the ownership record", Optional.empty(),
                        null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null);

            if (failedResult == null) {
                RemoteBackupSelectionValidator.Check after = RemoteBackupSelectionValidator.validate(storage, archiveDirectory, selection);
                if (!after.valid()) failedResult = fromFailure(after.failure(), null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null);
                else if (!RemoteBackupSelectionValidator.sameSnapshot(validated, after.selection()))
                    failedResult = failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.TRANSFER_FAILED,
                            "Remote archive or ownership metadata changed during download", Optional.empty(),
                            null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null);
            }
        }

        if (failedResult != null) return cleanupFailure(failedResult, temporary);

        ArchiveResult zipValidation;
        try {
            zipValidation = ZipArchives.validate(temporary, ExtractionLimits.defaults());
        } catch (IOException | RuntimeException invalidZip) {
            return cleanupFailure(failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.ZIP_INVALID,
                    "Downloaded bytes match the ownership record but ZIP validation failed: " + invalidZip.getMessage(), Optional.empty(),
                    null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null), temporary);
        }

        try {
            BasicFileAttributes directoryAttributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!directoryAttributes.isDirectory() || directoryAttributes.isSymbolicLink())
                return cleanupFailure(failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.FINALIZATION_FAILED,
                        "Destination directory changed or is no longer a safe directory", Optional.empty(),
                        null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null), temporary);
            Files.createLink(finalPath, temporary);
        } catch (FileAlreadyExistsException collision) {
            return cleanupFailure(failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.DESTINATION_EXISTS,
                    "Destination archive appeared during download and was left untouched", Optional.empty(),
                    null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null), temporary);
        } catch (IOException | RuntimeException finalizationFailure) {
            return cleanupFailure(failure(validated.path(), validated.ownership(), RemoteBackupDownloadResult.Status.FINALIZATION_FAILED,
                    "Filesystem could not publish the verified archive without replacement: " + finalizationFailure.getMessage(), Optional.empty(),
                    null, OptionalLong.of(copied.bytesRead()), Optional.of(copied.sha256()), null), temporary);
        }

        Optional<Path> remainingTemporary = Optional.empty();
        Optional<String> cleanupWarning = Optional.empty();
        try { Files.delete(temporary); }
        catch (IOException | RuntimeException cleanupFailure) {
            remainingTemporary = Optional.of(temporary);
            cleanupWarning = Optional.of("Verified archive was published, but temporary link cleanup failed at " + temporary
                    + ": " + cleanupFailure.getMessage());
        }
        return new RemoteBackupDownloadResult(validated.path(), Optional.of(validated.ownership().ownerId()),
                OptionalLong.of(validated.ownership().size()), OptionalLong.of(copied.bytesRead()),
                Optional.of(validated.ownership().sha256()), Optional.of(copied.sha256()), Optional.of(finalPath),
                RemoteBackupDownloadResult.Status.DOWNLOADED, true, true, remainingTemporary,
                clock.instant(), cleanupWarning, Optional.empty(), Optional.of(validated.ownership().completedAt()),
                OptionalLong.of(zipValidation.uncompressedBytes()));
    }

    private RemoteBackupDownloadResult transferFailure(RemoteBackupSelectionValidator.Selection selection,
                                                        RemoteFileDigest.TransferFailure failure) {
        RemoteBackupDownloadResult.Status status = switch (failure.stage()) {
            case SIZE_LIMIT -> RemoteBackupDownloadResult.Status.SIZE_MISMATCH;
            case REMOTE_READ, LOCAL_WRITE -> RemoteBackupDownloadResult.Status.TRANSFER_FAILED;
        };
        return failure(selection.path(), selection.ownership(), status, failure.getMessage(), storageFailure(failure),
                null, failure.bytesRead(), Optional.empty(), null);
    }

    private RemoteBackupDownloadResult fromFailure(RemoteBackupSelectionValidator.Failure failure, Path temp,
                                                    OptionalLong actualBytes, Optional<String> actualDigest, Path finalPath) {
        return failure(failure.path(), failure.ownership(), mapStatus(failure.status()), failure.detail(), failure.storageFailure(),
                finalPath, actualBytes, actualDigest, temp);
    }

    private RemoteBackupDownloadResult cleanupFailure(RemoteBackupDownloadResult failure, Path temporary) {
        if (temporary == null) return failure;
        try {
            Files.deleteIfExists(temporary);
            return failure;
        } catch (IOException | SecurityException cleanupFailure) {
            String detail = failure.detail().orElse("") + "; temporary file remains at " + temporary + ": " + cleanupFailure.getMessage();
            return new RemoteBackupDownloadResult(failure.remoteArchive(), failure.ownerId(), failure.expectedSizeBytes(),
                    failure.transferredBytes(), failure.expectedSha256(), failure.actualSha256(), failure.localArchive(),
                    failure.status(), failure.zipValidated(), failure.finalized(), Optional.of(temporary), failure.completedAt(),
                    Optional.of(detail), failure.storageFailure());
        }
    }

    private RemoteBackupDownloadResult failure(RemotePath path, ManagedBackup record, RemoteBackupDownloadResult.Status status,
                                               String detail, Optional<StorageException.Kind> storageFailure,
                                               Path finalPath, OptionalLong actualBytes, Optional<String> actualDigest,
                                               Path temporary) {
        return new RemoteBackupDownloadResult(path, record == null ? Optional.empty() : Optional.of(record.ownerId()),
                record == null ? OptionalLong.empty() : OptionalLong.of(record.size()), actualBytes,
                record == null ? Optional.empty() : Optional.of(record.sha256()), actualDigest,
                Optional.ofNullable(finalPath), status, false, finalPath != null,
                Optional.ofNullable(temporary), clock.instant(), Optional.ofNullable(detail), storageFailure);
    }

    private static RemoteBackupDownloadResult.Status mapStatus(RemoteBackupVerificationResult.Status status) {
        return switch (status) {
            case INVALID_SELECTION -> RemoteBackupDownloadResult.Status.INVALID_SELECTION;
            case ARCHIVE_MISSING -> RemoteBackupDownloadResult.Status.ARCHIVE_MISSING;
            case UNMANAGED_ARCHIVE -> RemoteBackupDownloadResult.Status.UNMANAGED_ARCHIVE;
            case AMBIGUOUS_IDENTITY -> RemoteBackupDownloadResult.Status.AMBIGUOUS_IDENTITY;
            case SIZE_MISMATCH -> RemoteBackupDownloadResult.Status.SIZE_MISMATCH;
            case OWNERSHIP_UNAVAILABLE -> RemoteBackupDownloadResult.Status.OWNERSHIP_UNAVAILABLE;
            case DIGEST_MISMATCH -> RemoteBackupDownloadResult.Status.DIGEST_MISMATCH;
            case VERIFIED, VERIFICATION_FAILED -> RemoteBackupDownloadResult.Status.TRANSFER_FAILED;
        };
    }

    private static boolean existsWithoutFollowing(Path path) {
        return Files.exists(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static Optional<StorageException.Kind> storageFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof StorageException storageFailure) return Optional.of(storageFailure.kind());
        return Optional.empty();
    }
}
