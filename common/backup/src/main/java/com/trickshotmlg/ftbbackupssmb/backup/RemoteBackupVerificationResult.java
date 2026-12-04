package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/** Immutable outcome of one on-demand comparison against a currently validated ownership record. */
public record RemoteBackupVerificationResult(
        RemotePath archive,
        Optional<String> ownerId,
        OptionalLong expectedSizeBytes,
        OptionalLong actualStreamedSizeBytes,
        Optional<String> expectedSha256,
        Optional<String> actualSha256,
        Status status,
        Instant checkedAt,
        Optional<String> detail,
        Optional<StorageException.Kind> storageFailure) {

    public RemoteBackupVerificationResult {
        Objects.requireNonNull(archive);
        ownerId = Objects.requireNonNull(ownerId);
        Objects.requireNonNull(expectedSizeBytes);
        Objects.requireNonNull(actualStreamedSizeBytes);
        expectedSha256 = Objects.requireNonNull(expectedSha256);
        actualSha256 = Objects.requireNonNull(actualSha256);
        Objects.requireNonNull(status);
        Objects.requireNonNull(checkedAt);
        detail = Objects.requireNonNull(detail);
        storageFailure = Objects.requireNonNull(storageFailure);
    }

    public enum Status {
        /** The complete stream matched both the current record's byte count and SHA-256. */
        VERIFIED,
        DIGEST_MISMATCH,
        SIZE_MISMATCH,
        ARCHIVE_MISSING,
        UNMANAGED_ARCHIVE,
        OWNERSHIP_UNAVAILABLE,
        AMBIGUOUS_IDENTITY,
        INVALID_SELECTION,
        VERIFICATION_FAILED
    }
}
