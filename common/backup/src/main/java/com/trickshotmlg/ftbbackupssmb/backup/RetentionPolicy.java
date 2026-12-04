package com.trickshotmlg.ftbbackupssmb.backup;

import java.util.Objects;

/** Limits applied to one independently owned remote backup collection. */
public record RetentionPolicy(String ownerId, int maxBackups, int maxAgeDays, long maxTotalSizeGib) {
    public RetentionPolicy {
        Objects.requireNonNull(ownerId);
        if (!ownerId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,47}") || ownerId.equalsIgnoreCase("CON")
                || ownerId.equalsIgnoreCase("PRN") || ownerId.equalsIgnoreCase("AUX")
                || ownerId.equalsIgnoreCase("NUL") || ownerId.matches("(?i)(COM|LPT)[1-9]"))
            throw new IllegalArgumentException("retention.owner_id must be a portable identifier (letters, digits, _ or -)");
        ownerId = ownerId.toLowerCase(java.util.Locale.ROOT);
        if (maxBackups < 0 || maxAgeDays < 0 || maxTotalSizeGib < 0) throw new IllegalArgumentException("Retention limits cannot be negative");
        if (maxBackups == 0 && maxAgeDays == 0 && maxTotalSizeGib == 0) throw new IllegalArgumentException("At least one retention limit must be enabled");
    }

    public long maxTotalBytes() {
        try { return Math.multiplyExact(maxTotalSizeGib, 1024L * 1024 * 1024); }
        catch (ArithmeticException e) { throw new IllegalArgumentException("retention.max_total_size_gib is too large", e); }
    }
}
