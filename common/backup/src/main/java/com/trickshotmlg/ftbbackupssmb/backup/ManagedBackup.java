package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.time.Instant;
import java.util.Objects;

/** Validated ownership metadata for a completed remote archive. */
public record ManagedBackup(String ownerId, RemotePath archive, Instant completedAt, long size, String sha256) {
    public ManagedBackup {
        Objects.requireNonNull(ownerId); Objects.requireNonNull(archive); Objects.requireNonNull(completedAt); Objects.requireNonNull(sha256);
        if (archive.isRoot() || archive.segments().size() != 1 || archive.toString().endsWith(".part")) throw new IllegalArgumentException("Managed archive must be a leaf file");
        if (size < 0 || !sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid managed archive size or SHA-256");
    }
}
