package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Immutable inventory snapshot. A false {@link #complete()} means ownership or file enumeration was partial. */
public record RemoteBackupInventoryResult(
        List<RemoteBackupEntry> entries,
        List<Diagnostic> diagnostics,
        boolean complete) {

    public RemoteBackupInventoryResult {
        entries = List.copyOf(entries);
        diagnostics = List.copyOf(diagnostics);
    }

    /** A non-fatal inconsistency or an operation failure that prevented a complete read. */
    public record Diagnostic(Code code, Optional<RemotePath> path, String message,
                             Optional<StorageException.Kind> storageFailure) {
        public Diagnostic {
            Objects.requireNonNull(code);
            path = Objects.requireNonNull(path);
            Objects.requireNonNull(message);
            storageFailure = Objects.requireNonNull(storageFailure);
        }

        public enum Code {
            STORAGE_FAILURE,
            INVALID_OWNER_COLLECTION,
            INVALID_METADATA,
            UNSUPPORTED_METADATA_VERSION,
            CONFLICTING_OWNERSHIP,
            AMBIGUOUS_ARCHIVE_IDENTITY,
            MISSING_ARCHIVE,
            ARCHIVE_SIZE_MISMATCH,
            UNSAFE_ARCHIVE_NAME,
            INAPPROPRIATE_TARGET
        }
    }
}
