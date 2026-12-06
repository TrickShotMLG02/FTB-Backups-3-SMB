package com.trickshotmlg.ftbbackupssmb.integration;

/** Selects whether the archival callback first creates FTB's local ZIP or streams the ZIP directly to SMB. */
public enum BackupCreationMode {
    LOCAL_FIRST,
    REMOTE_ONLY
}
