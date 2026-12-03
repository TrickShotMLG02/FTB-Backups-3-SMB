package com.trickshotmlg.ftbbackupssmb.storage;

import java.io.IOException;

/** An I/O failure reported by a storage backend. */
public class StorageException extends IOException {
    public enum Kind { NOT_FOUND, ALREADY_EXISTS, PERMISSION_DENIED, AUTHENTICATION_FAILED, CONNECTION_FAILED, TIMEOUT, INVALID_OPERATION, CLOSED, UNSUPPORTED, OTHER }
    private final Kind kind;
    public StorageException(Kind kind, String message, Throwable cause) { super(message, cause); this.kind = java.util.Objects.requireNonNull(kind); }
    public Kind kind() { return kind; }
    public StorageException(String message, Throwable cause) { this(Kind.OTHER, message, cause); }
    public StorageException(String message) { this(Kind.OTHER, message, null); }
}
