package com.trickshotmlg.ftbbackupssmb.archival;

import java.io.IOException;

/** A credential-safe failure indicating that an archive cannot be created within recovery limits. */
public final class ArchiveLimitException extends IOException {
    public ArchiveLimitException(String message) { super(message); }
}
