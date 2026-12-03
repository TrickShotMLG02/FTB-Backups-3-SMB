package com.trickshotmlg.ftbbackupssmb.storage;

import java.io.IOException;

/** An I/O failure reported by a storage backend. */
public class StorageException extends IOException {
    public StorageException(String message, Throwable cause) { super(message, cause); }
    public StorageException(String message) { super(message); }
}
