package com.trickshotmlg.ftbbackupssmb.storage;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StorageExceptionTest {
    @Test void retainsCategoryAndCause() {
        var cause=new java.io.IOException("transport");
        var failure=new StorageException(StorageException.Kind.CONNECTION_FAILED,"connection failed",cause);
        assertEquals(StorageException.Kind.CONNECTION_FAILED,failure.kind());
        assertSame(cause,failure.getCause());
        assertEquals("connection failed",failure.getMessage());
    }
    @Test void legacyConstructorsDefaultToOther() {
        assertEquals(StorageException.Kind.OTHER,new StorageException("failure").kind());
    }
}
