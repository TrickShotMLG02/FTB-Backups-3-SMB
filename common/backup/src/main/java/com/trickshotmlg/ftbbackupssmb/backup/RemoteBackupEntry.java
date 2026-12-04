package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.util.Objects;
import java.util.Optional;

/** One safe direct-child ZIP path or one safe ownership record whose archive is absent. */
public record RemoteBackupEntry(
        RemotePath path,
        Optional<FileMetadata> remoteMetadata,
        Optional<ManagedBackup> ownership,
        Status status,
        IntegrityStatus integrityStatus) {

    public RemoteBackupEntry {
        Objects.requireNonNull(path);
        remoteMetadata = Objects.requireNonNull(remoteMetadata);
        ownership = Objects.requireNonNull(ownership);
        Objects.requireNonNull(status);
        Objects.requireNonNull(integrityStatus);
    }

    /** Filesystem timestamps describe the remote file and are not backup completion times. */
    public Optional<java.time.Instant> filesystemModifiedAt() {
        return remoteMetadata.map(FileMetadata::modifiedAt);
    }

    public enum Status {
        /** Valid unique ownership record; remote size agrees with its recorded size. */
        MANAGED_SIZE_MATCH,
        /** Valid unique ownership record; remote size disagrees with its recorded size. */
        MANAGED_SIZE_MISMATCH,
        /** Valid unique ownership record; the backend did not report a comparable size. */
        MANAGED_SIZE_UNKNOWN,
        /** The path was listed, but the follow-up metadata request failed or found an inappropriate target. */
        ARCHIVE_METADATA_UNAVAILABLE,
        /** A directory or other inappropriate remote target occupies the recorded archive path. */
        INAPPROPRIATE_TARGET,
        /** An ownership record refers to an archive that was not found. */
        MISSING_ARCHIVE,
        /** No valid ownership claim exists and the ownership namespace scan was complete. */
        UNMANAGED,
        /** Incomplete metadata scanning means ownership cannot safely be classified. */
        OWNERSHIP_UNKNOWN,
        /** Case or portable-filesystem aliases make the ownership relationship ambiguous. */
        AMBIGUOUS_IDENTITY
    }

    /** Discovery reads metadata only; archive contents have not been hashed. */
    public enum IntegrityStatus { NOT_VERIFIED }
}
