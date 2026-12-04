package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;

import java.io.IOException;
import java.util.*;

/** Shared strict revalidation for operations that consume a previous inventory selection. */
final class RemoteBackupSelectionValidator {
    private RemoteBackupSelectionValidator() { }

    static Check validate(Storage storage, RemotePath directory, RemoteBackupEntry selection) {
        RemotePath path = selection.path();
        String filename;
        try {
            if (!directChild(directory, path))
                return failure(path, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                        "Selected path is not a direct child of the configured archive directory", Optional.empty());
            filename = fileName(path);
            ManagedBackup.validateArchivePath(RemotePath.of(filename));
            if (!filename.toLowerCase(Locale.ROOT).endsWith(".zip"))
                return failure(path, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                        "Selected path is not a ZIP archive", Optional.empty());
        } catch (IllegalArgumentException unsafe) {
            return failure(path, null, RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                    unsafe.getMessage(), Optional.empty());
        }

        RemoteBackupInventoryResult inventory = new RemoteBackupInventory(storage).scan(directory);
        if (!inventory.complete()) {
            Optional<StorageException.Kind> kind = inventory.diagnostics().stream()
                    .flatMap(diagnostic -> diagnostic.storageFailure().stream()).findFirst();
            String message = inventory.diagnostics().stream().map(RemoteBackupInventoryResult.Diagnostic::message)
                    .findFirst().orElse("Remote inventory is incomplete");
            return failure(path, null, kind.isPresent() ? RemoteBackupVerificationResult.Status.VERIFICATION_FAILED
                    : RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE, message, kind);
        }

        RemoteBackupEntry current = exactEntry(inventory, path);
        if (current == null) {
            if (hasAmbiguousAlias(inventory, filename))
                return failure(path, null, RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY,
                        "A case-equivalent or filesystem-alias archive is present", Optional.empty());
            try {
                Optional<FileMetadata> file = storage.metadata(path);
                if (file.isEmpty()) return failure(path, null,
                        RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, "Selected archive is missing", Optional.empty());
                return selection.ownership().isEmpty()
                        ? failure(path, null, RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                                "No trusted ownership record exists for this archive", Optional.empty())
                        : failure(path, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                                "Archive is present but is no longer uniquely associated with the selected ownership record", Optional.empty());
            } catch (IOException failure) {
                return failure(path, null, RemoteBackupVerificationResult.Status.VERIFICATION_FAILED,
                        "Unable to recheck selected archive: " + failure.getMessage(), storageFailure(failure));
            }
        }

        switch (current.status()) {
            case AMBIGUOUS_IDENTITY -> { return failure(path, null,
                    RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY, "Archive ownership or filename identity is ambiguous", Optional.empty()); }
            case MISSING_ARCHIVE -> { return failure(path, current.ownership().orElse(null),
                    RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, "Ownership record references a missing archive", Optional.empty()); }
            case UNMANAGED -> {
                return selection.ownership().isEmpty()
                        ? failure(path, null, RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                                "No trusted ownership record exists for this archive", Optional.empty())
                        : failure(path, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                                "The selected ownership record no longer exists", Optional.empty());
            }
            case OWNERSHIP_UNKNOWN -> { return failure(path, null,
                    RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                    "Ownership could not be established from a complete metadata scan", Optional.empty()); }
            case ARCHIVE_METADATA_UNAVAILABLE, INAPPROPRIATE_TARGET -> { return failure(path, null,
                    RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, "Archive path is not currently a readable file", Optional.empty()); }
            default -> { }
        }

        ManagedBackup requested = selection.ownership().orElse(null);
        ManagedBackup registered = current.ownership().orElse(null);
        if (requested == null || registered == null || !registered.equals(requested)
                || !registered.archive().toString().equals(filename))
            return failure(path, null, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                    "Selected backup identity no longer matches a current ownership record", Optional.empty());

        BackupOwnershipStore store = new BackupOwnershipStore(storage, directory, registered.ownerId());
        try {
            Optional<ManagedBackup> persisted = store.read(registered.archive());
            if (persisted.isEmpty() || !persisted.get().equals(registered))
                return failure(path, registered, RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                        "Ownership record changed during selection revalidation", Optional.empty());
            requireUniqueClaim(store, registered);
        } catch (IOException failure) {
            return failure(path, registered, ownershipFailureStatus(failure),
                    "Ownership namespace could not be validated: " + failure.getMessage(), storageFailure(failure));
        }

        RemotePath remotePath = directory.resolve(filename);
        FileMetadata metadata;
        try {
            Optional<FileMetadata> found = storage.metadata(remotePath);
            if (found.isEmpty()) return failure(path, registered, RemoteBackupVerificationResult.Status.ARCHIVE_MISSING,
                    "Archive is missing", Optional.empty());
            metadata = found.get();
        } catch (IOException failure) {
            return failure(path, registered, RemoteBackupVerificationResult.Status.VERIFICATION_FAILED,
                    "Unable to read archive metadata: " + failure.getMessage(), storageFailure(failure));
        }
        if (metadata.directory()) return failure(path, registered, RemoteBackupVerificationResult.Status.VERIFICATION_FAILED,
                "Archive path resolves to a directory", Optional.empty());
        if (metadata.size() >= 0 && metadata.size() != registered.size())
            return failure(path, registered, RemoteBackupVerificationResult.Status.SIZE_MISMATCH,
                    "Remote metadata reports " + metadata.size() + " bytes; the record expects " + registered.size(), Optional.empty());
        return new Check(new Selection(path, remotePath, filename, registered, metadata, store), null);
    }

    private static Check failure(RemotePath path, ManagedBackup record, RemoteBackupVerificationResult.Status status,
                                 String detail, Optional<StorageException.Kind> storageFailure) {
        return new Check(null, new Failure(path, record, status, detail, storageFailure));
    }

    private static void requireUniqueClaim(BackupOwnershipStore store, ManagedBackup record) throws IOException {
        List<ManagedBackup> claims = store.allOwnerClaims();
        long matching = claims.stream().filter(claim -> claim.archive().equals(record.archive())).count();
        if (matching != 1) throw new IOException("Conflicting ownership claims for archive");
    }

    private static RemoteBackupVerificationResult.Status ownershipFailureStatus(IOException failure) {
        if (storageFailure(failure).isPresent()) return RemoteBackupVerificationResult.Status.VERIFICATION_FAILED;
        return failure.getMessage() != null && failure.getMessage().contains("Conflicting")
                ? RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY
                : RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE;
    }

    private static Optional<StorageException.Kind> storageFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof StorageException storageFailure) return Optional.of(storageFailure.kind());
        return Optional.empty();
    }

    private static boolean directChild(RemotePath directory, RemotePath path) {
        return path.segments().size() == directory.segments().size() + 1
                && path.parent().filter(directory::equals).isPresent();
    }
    private static RemoteBackupEntry exactEntry(RemoteBackupInventoryResult inventory, RemotePath path) {
        return inventory.entries().stream().filter(entry -> entry.path().equals(path)).findFirst().orElse(null);
    }
    private static boolean hasAmbiguousAlias(RemoteBackupInventoryResult inventory, String filename) {
        String wanted = identity(filename);
        return inventory.entries().stream().anyMatch(entry -> identity(fileName(entry.path())).equals(wanted)
                && entry.status() == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY);
    }
    private static String fileName(RemotePath path) { return path.segments().get(path.segments().size() - 1); }
    private static String identity(String filename) { return filename.toLowerCase(Locale.ROOT).replaceAll("[ .]+$", ""); }
    private static boolean sameSnapshot(FileMetadata first, FileMetadata second) {
        return first.path().equals(second.path()) && first.directory() == second.directory()
                && first.size() == second.size() && Objects.equals(first.modifiedAt(), second.modifiedAt());
    }

    record Selection(RemotePath path, RemotePath remotePath, String filename, ManagedBackup ownership,
                     FileMetadata metadata, BackupOwnershipStore ownershipStore) { }
    record Failure(RemotePath path, ManagedBackup ownership, RemoteBackupVerificationResult.Status status,
                   String detail, Optional<StorageException.Kind> storageFailure) { }
    record Check(Selection selection, Failure failure) {
        Check { if ((selection == null) == (failure == null)) throw new IllegalArgumentException("Expected exactly one validation outcome"); }
        boolean valid() { return selection != null; }
    }

    static boolean sameSnapshot(Selection before, Selection after) {
        return before.path().equals(after.path()) && before.remotePath().equals(after.remotePath())
                && before.ownership().equals(after.ownership()) && sameSnapshot(before.metadata(), after.metadata());
    }
}
