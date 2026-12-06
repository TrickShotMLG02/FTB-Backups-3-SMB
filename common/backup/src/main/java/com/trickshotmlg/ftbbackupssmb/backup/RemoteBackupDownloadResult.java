package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Immutable download outcome. Expected values come from the ownership record established during this operation;
 * transferred bytes and digest are reported only when available. {@code finalized} and {@code localArchive} mean
 * the completed local name was published without replacing an existing path. A remaining temporary path is
 * reported if cleanup failed, including the case where publication succeeded but its extra staging link remained.
 */
public record RemoteBackupDownloadResult(
        RemotePath remoteArchive,
        Optional<String> ownerId,
        OptionalLong expectedSizeBytes,
        OptionalLong transferredBytes,
        Optional<String> expectedSha256,
        Optional<String> actualSha256,
        Optional<Path> localArchive,
        Status status,
        boolean zipValidated,
        boolean finalized,
        Optional<Path> remainingTemporaryFile,
        Instant completedAt,
        Optional<String> detail,
        Optional<StorageException.Kind> storageFailure,
        Optional<Instant> recordedCompletedAt,
        OptionalLong validatedUncompressedBytes) {

    /** Compatibility constructor for callers that do not need validated archive metadata. */
    public RemoteBackupDownloadResult(RemotePath remoteArchive, Optional<String> ownerId,
            OptionalLong expectedSizeBytes, OptionalLong transferredBytes, Optional<String> expectedSha256,
            Optional<String> actualSha256, Optional<Path> localArchive, Status status, boolean zipValidated,
            boolean finalized, Optional<Path> remainingTemporaryFile, Instant completedAt, Optional<String> detail,
            Optional<StorageException.Kind> storageFailure) {
        this(remoteArchive, ownerId, expectedSizeBytes, transferredBytes, expectedSha256, actualSha256, localArchive,
                status, zipValidated, finalized, remainingTemporaryFile, completedAt, detail, storageFailure,
                Optional.empty(), OptionalLong.empty());
    }

    public RemoteBackupDownloadResult {
        Objects.requireNonNull(remoteArchive);
        ownerId = Objects.requireNonNull(ownerId);
        Objects.requireNonNull(expectedSizeBytes);
        Objects.requireNonNull(transferredBytes);
        expectedSha256 = Objects.requireNonNull(expectedSha256);
        actualSha256 = Objects.requireNonNull(actualSha256);
        localArchive = Objects.requireNonNull(localArchive);
        Objects.requireNonNull(status);
        remainingTemporaryFile = Objects.requireNonNull(remainingTemporaryFile);
        Objects.requireNonNull(completedAt);
        detail = Objects.requireNonNull(detail);
        storageFailure = Objects.requireNonNull(storageFailure);
        recordedCompletedAt = Objects.requireNonNull(recordedCompletedAt);
        Objects.requireNonNull(validatedUncompressedBytes);
        if (validatedUncompressedBytes.isPresent() && validatedUncompressedBytes.getAsLong() < 0)
            throw new IllegalArgumentException("Validated uncompressed bytes must not be negative");
        if (finalized != localArchive.isPresent()) throw new IllegalArgumentException("Final path must match finalization status");
        if (status == Status.DOWNLOADED && (!finalized || !zipValidated))
            throw new IllegalArgumentException("Successful downloads must be finalized and ZIP-validated");
    }

    public enum Status {
        /** The bytes matched ownership, passed ZIP validation and were finalized locally. */
        DOWNLOADED,
        /** The selected archive path was unsafe or did not match the configured directory. */
        INVALID_SELECTION,
        ARCHIVE_MISSING,
        UNMANAGED_ARCHIVE,
        OWNERSHIP_UNAVAILABLE,
        AMBIGUOUS_IDENTITY,
        SIZE_MISMATCH,
        DIGEST_MISMATCH,
        /** Ownership digest matched, but the staged content was not a valid archive under the project limits. */
        ZIP_INVALID,
        DESTINATION_INVALID,
        DESTINATION_EXISTS,
        TRANSFER_FAILED,
        FINALIZATION_FAILED
    }
}
