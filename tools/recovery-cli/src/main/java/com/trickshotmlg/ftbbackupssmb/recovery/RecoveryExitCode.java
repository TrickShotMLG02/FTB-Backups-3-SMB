package com.trickshotmlg.ftbbackupssmb.recovery;

/** Stable process exit categories for the standalone recovery application. */
public enum RecoveryExitCode {
    SUCCESS(0),
    ARGUMENTS_OR_CONFIGURATION(2),
    CREDENTIALS_OR_AUTHENTICATION(3),
    STORAGE_FAILURE(4),
    SELECTION_OR_OWNERSHIP_FAILURE(5),
    INTEGRITY_OR_ARCHIVE_FAILURE(6),
    LOCAL_PREPARATION_OR_EXTRACTION_FAILURE(7),
    CLEANUP_FAILURE(8);

    private final int value;

    RecoveryExitCode(int value) { this.value = value; }

    public int value() { return value; }
}
