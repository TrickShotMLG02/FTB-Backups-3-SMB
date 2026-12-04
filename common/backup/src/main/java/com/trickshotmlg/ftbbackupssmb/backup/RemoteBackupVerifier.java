package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.IOException;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Streams a selected managed archive against its current ownership record. Storage is borrowed; verification is
 * read-only and writes no durable verification state. The existing namespace lock is held for the scan, stream and
 * rechecks, so cooperating publication or retention operations in this namespace wait. External SMB writers are
 * not locked, and path-based SMB operations cannot provide an atomic remote snapshot or identify every symbolic
 * link/reparse point. Metadata is rechecked after streaming, but an external replacement that preserves observable
 * metadata can evade detection. A matching digest does not validate ZIP structure, extraction safety or restore
 * success, and no verification state is persisted.
 */
public final class RemoteBackupVerifier {
    private final Storage storage;
    private final Clock clock;

    public RemoteBackupVerifier(Storage storage) { this(storage, Clock.systemUTC()); }

    /** Clock injection makes result timestamps deterministic for tests and shared time sources. */
    public RemoteBackupVerifier(Storage storage, Clock clock) {
        this.storage = Objects.requireNonNull(storage);
        this.clock = Objects.requireNonNull(clock);
    }

    /** Revalidates one inventory selection and verifies it only if it is currently uniquely managed. */
    public RemoteBackupVerificationResult verify(RemotePath archiveDirectory, RemoteBackupEntry selection) {
        Objects.requireNonNull(archiveDirectory);
        Objects.requireNonNull(selection);
        synchronized (BackupNamespaceLock.lockFor(archiveDirectory)) {
            RemoteBackupSelectionValidator.Check before = RemoteBackupSelectionValidator.validate(storage, archiveDirectory, selection);
            if (!before.valid()) return fromFailure(before.failure(), OptionalLong.empty(), null);
            RemoteBackupSelectionValidator.Selection validated = before.selection();

            RemoteFileDigest digest;
            try { digest = RemoteFileDigest.calculate(storage, validated.remotePath()); }
            catch (RemoteFileDigest.ReadFailure failure) {
                return result(validated.path(), validated.ownership(), failure.bytesRead(), null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, failure.getMessage(), storageFailure(failure));
            } catch (IOException failure) {
                return result(validated.path(), validated.ownership(), OptionalLong.empty(), null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED,
                        "Unable to read archive contents: " + failure.getMessage(), storageFailure(failure));
            }
            OptionalLong actualSize = OptionalLong.of(digest.bytesRead());
            if (digest.bytesRead() != validated.ownership().size())
                return result(validated.path(), validated.ownership(), actualSize, digest.sha256(),
                        RemoteBackupVerificationResult.Status.SIZE_MISMATCH, "Streamed byte count does not match the ownership record", Optional.empty());
            if (!digest.sha256().equals(validated.ownership().sha256()))
                return result(validated.path(), validated.ownership(), actualSize, digest.sha256(),
                        RemoteBackupVerificationResult.Status.DIGEST_MISMATCH, "Streamed SHA-256 does not match the ownership record", Optional.empty());

            RemoteBackupSelectionValidator.Check after = RemoteBackupSelectionValidator.validate(storage, archiveDirectory, selection);
            if (!after.valid()) return fromFailure(after.failure(), actualSize, digest.sha256());
            if (!RemoteBackupSelectionValidator.sameSnapshot(validated, after.selection()))
                return result(validated.path(), validated.ownership(), actualSize, digest.sha256(),
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive or ownership metadata changed during verification", Optional.empty());
            return result(validated.path(), validated.ownership(), actualSize, digest.sha256(),
                    RemoteBackupVerificationResult.Status.VERIFIED, "Streamed archive matches the recorded size and SHA-256", Optional.empty());
        }
    }

    private RemoteBackupVerificationResult fromFailure(RemoteBackupSelectionValidator.Failure failure,
                                                         OptionalLong actualSize, String actualDigest) {
        return result(failure.path(), failure.ownership(), actualSize, actualDigest, failure.status(), failure.detail(), failure.storageFailure());
    }

    private RemoteBackupVerificationResult result(RemotePath archive, ManagedBackup record, OptionalLong actualSize, String actualDigest,
                                                    RemoteBackupVerificationResult.Status status, String detail,
                                                    Optional<StorageException.Kind> storageFailure) {
        return new RemoteBackupVerificationResult(
                archive,
                record == null ? Optional.empty() : Optional.of(record.ownerId()),
                record == null ? OptionalLong.empty() : OptionalLong.of(record.size()), actualSize,
                record == null ? Optional.empty() : Optional.of(record.sha256()), Optional.ofNullable(actualDigest),
                status, clock.instant(), Optional.ofNullable(detail), storageFailure);
    }

    private static Optional<StorageException.Kind> storageFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof StorageException storageFailure) return Optional.of(storageFailure.kind());
        return Optional.empty();
    }
}
