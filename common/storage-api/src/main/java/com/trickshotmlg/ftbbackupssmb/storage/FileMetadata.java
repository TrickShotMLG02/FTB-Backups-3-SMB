package com.trickshotmlg.ftbbackupssmb.storage;

import java.time.Instant;
import java.util.Objects;

/** Metadata for a file or directory in remote storage. Directory size may be absent. */
public record FileMetadata(RemotePath path, boolean directory, long size, Instant modifiedAt) {
    public FileMetadata {
        Objects.requireNonNull(path, "path");
        if (size < -1) throw new IllegalArgumentException("size must be -1 (unknown) or non-negative");
    }
}
