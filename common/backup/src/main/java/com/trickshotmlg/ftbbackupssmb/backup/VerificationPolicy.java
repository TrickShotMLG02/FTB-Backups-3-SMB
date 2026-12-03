package com.trickshotmlg.ftbbackupssmb.backup;

/** Remote verification performed before a temporary archive is published. */
public enum VerificationPolicy {
    /** Performs no additional remote read or metadata check. */
    NONE,
    /** Compares the remote file size with the number of archive bytes written. */
    SIZE,
    /** Reads the remote archive back and compares its SHA-256 digest with the written bytes. */
    SHA256
}
