package com.trickshotmlg.ftbbackupssmb.backup;

import java.io.IOException;

/** Indicates the current published archive could not be confirmed intact before retention. */
public final class CurrentBackupIntegrityException extends IOException {
    public CurrentBackupIntegrityException(String message) { super(message); }
    public CurrentBackupIntegrityException(String message, Throwable cause) { super(message, cause); }
}
