package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.IOException;
import java.time.Clock;
import java.util.*;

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
            RemotePath selectedPath = selection.path();
            String filename;
            try {
                if (!directChild(archiveDirectory, selectedPath))
                    return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                            "Selected path is not a direct child of the configured archive directory", null);
                filename = fileName(selectedPath);
                ManagedBackup.validateArchivePath(RemotePath.of(filename));
                if (!filename.toLowerCase(Locale.ROOT).endsWith(".zip"))
                    return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                            "Selected path is not a ZIP archive", null);
            } catch (IllegalArgumentException unsafe) {
                return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                        unsafe.getMessage(), unsafe);
            }

            RemoteBackupInventoryResult before = new RemoteBackupInventory(storage).scan(archiveDirectory);
            if (!before.complete()) return inventoryFailure(selectedPath, before);
            RemoteBackupEntry current = exactEntry(before, selectedPath);
            if (current == null) {
                if (hasAmbiguousAlias(before, filename))
                    return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY,
                            "A case-equivalent or filesystem-alias archive is present", null);
                return missingOrUnmanaged(selection);
            }
            switch (current.status()) {
                case AMBIGUOUS_IDENTITY -> { return result(selectedPath, null, null, null,
                        RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY, "Archive ownership or filename identity is ambiguous", null); }
                case MISSING_ARCHIVE -> { return result(selectedPath, current.ownership().orElse(null), null, null,
                        RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, "Ownership record references a missing archive", null); }
                case UNMANAGED -> {
                    if (selection.ownership().isEmpty()) return result(selectedPath, null, null, null,
                            RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE, "No trusted ownership record exists for this archive", null);
                    return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                            "The selected ownership record no longer exists", null);
                }
                case OWNERSHIP_UNKNOWN -> { return result(selectedPath, null, null, null,
                        RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE, "Ownership could not be established from a complete metadata scan", null); }
                case ARCHIVE_METADATA_UNAVAILABLE, INAPPROPRIATE_TARGET -> { return result(selectedPath, null, null, null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive path is not currently a readable file", null); }
                default -> { }
            }

            ManagedBackup requested = selection.ownership().orElse(null);
            ManagedBackup registered = current.ownership().orElse(null);
            if (requested == null || registered == null || !registered.equals(requested)
                    || !registered.archive().toString().equals(filename))
                return result(selectedPath, null, null, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                        "Selected backup identity no longer matches a current ownership record", null);

            BackupOwnershipStore ownerStore = new BackupOwnershipStore(storage, archiveDirectory, registered.ownerId());
            try {
                Optional<ManagedBackup> persisted = ownerStore.read(registered.archive());
                if (persisted.isEmpty() || !persisted.get().equals(registered))
                    return result(selectedPath, registered, null, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                            "Ownership record changed during selection revalidation", null);
                requireUniqueClaim(ownerStore, registered);
            } catch (IOException failure) {
                return result(selectedPath, registered, null, null, ownershipFailureStatus(failure),
                        "Ownership namespace could not be validated: " + failure.getMessage(), failure);
            }

            RemotePath remotePath = archiveDirectory.resolve(filename);
            FileMetadata metadataBefore;
            try {
                Optional<FileMetadata> found = storage.metadata(remotePath);
                if (found.isEmpty()) return result(selectedPath, registered, null, null,
                        RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, "Archive is missing", null);
                metadataBefore = found.get();
            } catch (IOException failure) {
                return result(selectedPath, registered, null, null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Unable to read archive metadata: " + failure.getMessage(), failure);
            }
            if (metadataBefore.directory()) return result(selectedPath, registered, null, null,
                    RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive path resolves to a directory", null);
            if (metadataBefore.size() >= 0 && metadataBefore.size() != registered.size())
                return result(selectedPath, registered, null, null, RemoteBackupVerificationResult.Status.SIZE_MISMATCH,
                        "Remote metadata reports " + metadataBefore.size() + " bytes; the record expects " + registered.size()
                                + ". Archive contents were not streamed.", null);

            RemoteFileDigest digest;
            try { digest = RemoteFileDigest.calculate(storage, remotePath); }
            catch (RemoteFileDigest.ReadFailure failure) {
                return result(selectedPath, registered, failure.bytesRead().isPresent() ? failure.bytesRead().getAsLong() : null, null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, failure.getMessage(), failure);
            } catch (IOException failure) {
                return result(selectedPath, registered, null, null,
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED,
                        "Unable to read archive contents: " + failure.getMessage(), failure);
            }
            OptionalLong actualSize = OptionalLong.of(digest.bytesRead());
            if (digest.bytesRead() != registered.size())
                return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                        RemoteBackupVerificationResult.Status.SIZE_MISMATCH, "Streamed byte count does not match the ownership record", null);
            if (!digest.sha256().equals(registered.sha256()))
                return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                        RemoteBackupVerificationResult.Status.DIGEST_MISMATCH, "Streamed SHA-256 does not match the ownership record", null);

            try {
                Optional<FileMetadata> afterMetadata = storage.metadata(remotePath);
                if (afterMetadata.isEmpty()) return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                        RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive disappeared after its contents were read", null);
                if (afterMetadata.get().directory() || !sameSnapshot(metadataBefore, afterMetadata.get()))
                    return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                            RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive metadata changed during verification", null);
                Optional<ManagedBackup> afterRecord = ownerStore.read(registered.archive());
                if (afterRecord.isEmpty() || !afterRecord.get().equals(registered))
                    return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                            RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE, "Ownership record changed during verification", null);
                requireUniqueClaim(ownerStore, registered);
                RemoteBackupInventoryResult afterInventory = new RemoteBackupInventory(storage).scan(archiveDirectory);
                RemoteBackupEntry finalEntry = exactEntry(afterInventory, selectedPath);
                if (!afterInventory.complete() || finalEntry == null || finalEntry.ownership().filter(registered::equals).isEmpty()) {
                    RemoteBackupVerificationResult.Status status = finalEntry != null
                            && finalEntry.status() == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY
                            ? RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY
                            : RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE;
                    return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(), status,
                            "Ownership or archive identity could not be reconfirmed after streaming", null);
                }
            } catch (IOException failure) {
                return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(), ownershipFailureStatus(failure),
                        "Post-stream identity check failed: " + failure.getMessage(), failure);
            }
            return result(selectedPath, registered, actualSize.getAsLong(), digest.sha256(),
                    RemoteBackupVerificationResult.Status.VERIFIED, "Streamed archive matches the recorded size and SHA-256", null);
        }
    }

    private RemoteBackupVerificationResult missingOrUnmanaged(RemoteBackupEntry selection) {
        try {
            Optional<FileMetadata> file = storage.metadata(selection.path());
            if (file.isEmpty())
                return result(selection.path(), selection.ownership().orElse(null), null, null,
                        RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, "Selected archive is missing", null);
            if (selection.ownership().isEmpty())
                return result(selection.path(), null, null, null, RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                        "No trusted ownership record exists for this archive", null);
            return result(selection.path(), null, null, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                    "Archive is present but is no longer uniquely associated with the selected ownership record", null);
        } catch (IOException failure) {
            return result(selection.path(), selection.ownership().orElse(null), null, null,
                    RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Unable to recheck selected archive: " + failure.getMessage(), failure);
        }
    }

    private RemoteBackupVerificationResult inventoryFailure(RemotePath path, RemoteBackupInventoryResult inventory) {
        Optional<StorageException.Kind> kind = inventory.diagnostics().stream()
                .flatMap(diagnostic -> diagnostic.storageFailure().stream()).findFirst();
        String details = inventory.diagnostics().stream().map(RemoteBackupInventoryResult.Diagnostic::message)
                .findFirst().orElse("Remote inventory is incomplete");
        return resultWithKind(path, null, OptionalLong.empty(), null,
                kind.isPresent() ? RemoteBackupVerificationResult.Status.VERIFICATION_FAILED
                        : RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                details, kind);
    }

    private RemoteBackupVerificationResult result(RemotePath path, ManagedBackup record, Long actualSize,
                                                   String actualDigest, RemoteBackupVerificationResult.Status status,
                                                   String detail, Throwable failure) {
        return resultWithKind(path, record, actualSize == null ? OptionalLong.empty() : OptionalLong.of(actualSize),
                actualDigest, status, detail, storageFailure(failure));
    }

    private RemoteBackupVerificationResult resultWithKind(RemotePath path, ManagedBackup record, OptionalLong actualSize,
                                                           String actualDigest, RemoteBackupVerificationResult.Status status,
                                                           String detail, Optional<StorageException.Kind> storageKind) {
        return new RemoteBackupVerificationResult(path,
                record == null ? Optional.empty() : Optional.of(record.ownerId()),
                record == null ? OptionalLong.empty() : OptionalLong.of(record.size()), actualSize,
                record == null ? Optional.empty() : Optional.of(record.sha256()), Optional.ofNullable(actualDigest),
                status, clock.instant(), Optional.ofNullable(detail), storageKind);
    }

    private static void requireUniqueClaim(BackupOwnershipStore store, ManagedBackup record) throws IOException {
        List<ManagedBackup> claims = store.allOwnerClaims();
        long matching = claims.stream().filter(claim -> claim.archive().equals(record.archive())).count();
        if (matching != 1) throw new IOException("Conflicting ownership claims for archive");
    }

    private static Optional<StorageException.Kind> storageFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof StorageException storageFailure) return Optional.of(storageFailure.kind());
        return Optional.empty();
    }

    private static RemoteBackupVerificationResult.Status ownershipFailureStatus(IOException failure) {
        if (storageFailure(failure).isPresent()) return RemoteBackupVerificationResult.Status.VERIFICATION_FAILED;
        return failure.getMessage() != null && failure.getMessage().contains("Conflicting")
                ? RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY
                : RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE;
    }

    private static RemoteBackupEntry exactEntry(RemoteBackupInventoryResult inventory, RemotePath path) {
        return inventory.entries().stream().filter(entry -> entry.path().equals(path)).findFirst().orElse(null);
    }

    private static boolean hasAmbiguousAlias(RemoteBackupInventoryResult inventory, String filename) {
        String wanted = identity(filename);
        return inventory.entries().stream().anyMatch(entry -> identity(fileName(entry.path())).equals(wanted)
                && entry.status() == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY);
    }

    private static boolean directChild(RemotePath directory, RemotePath path) {
        return path.segments().size() == directory.segments().size() + 1
                && path.parent().filter(directory::equals).isPresent();
    }

    private static boolean sameSnapshot(FileMetadata first, FileMetadata second) {
        return first.path().equals(second.path()) && first.directory() == second.directory()
                && first.size() == second.size() && Objects.equals(first.modifiedAt(), second.modifiedAt());
    }

    private static String fileName(RemotePath path) { return path.segments().get(path.segments().size() - 1); }
    private static String identity(String filename) { return filename.toLowerCase(Locale.ROOT).replaceAll("[ .]+$", ""); }
}
