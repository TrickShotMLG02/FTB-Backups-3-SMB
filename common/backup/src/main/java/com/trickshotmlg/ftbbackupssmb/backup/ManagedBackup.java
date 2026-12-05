package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.time.Instant;
import java.util.Objects;

/** Validated ownership metadata for a completed remote archive. */
public record ManagedBackup(String ownerId, RemotePath archive, Instant completedAt, long size, String sha256) {
    public ManagedBackup {
        Objects.requireNonNull(ownerId); Objects.requireNonNull(archive); Objects.requireNonNull(completedAt); Objects.requireNonNull(sha256);
        ownerId = ownerId.toLowerCase(java.util.Locale.ROOT);
        if (!ownerId.matches("[a-z0-9][a-z0-9_-]{0,47}")) throw new IllegalArgumentException("Invalid managed backup owner");
        validateArchivePath(archive);
        if (size < 0 || !sha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid managed archive size or SHA-256");
    }

    public static void validateArchivePath(RemotePath archive) {
        Objects.requireNonNull(archive, "archive");
        String name = archive.toString();
        if (archive.isRoot() || archive.segments().size() != 1 || name.endsWith(".part") || name.equals(".ftbbackupssmb")
                || name.endsWith(".") || name.endsWith(" ") || name.indexOf(':') >= 0 || name.indexOf('*') >= 0 || name.indexOf('?') >= 0
                || name.indexOf('"') >= 0 || name.indexOf('<') >= 0 || name.indexOf('>') >= 0 || name.indexOf('|') >= 0
                || !name.matches("[A-Za-z0-9][A-Za-z0-9._ -]{0,180}") || reserved(name))
            throw new IllegalArgumentException("Managed archive must be a safe direct-child filename");
    }

    private static boolean reserved(String name) {
        String base = name.split("\\.", 2)[0];
        return base.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])");
    }
}
