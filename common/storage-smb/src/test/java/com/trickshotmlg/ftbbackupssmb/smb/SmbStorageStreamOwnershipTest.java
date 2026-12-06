package com.trickshotmlg.ftbbackupssmb.smb;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SmbStorageStreamOwnershipTest {
    @Test void closesFileHandleWhenOutputStreamInitializationFails() {
        AtomicBoolean handleClosed = new AtomicBoolean();
        IOException primary = new IOException("stream initialization failed");

        IOException actual = assertThrows(IOException.class, () -> SmbStorage.managedOutputStream(
                () -> handleClosed.set(true), () -> { throw primary; }));

        assertSame(primary, actual);
        assertTrue(handleClosed.get());
    }

    @Test void preservesStreamInitializationFailureWhenFileHandleCloseAlsoFails() {
        IOException primary = new IOException("stream initialization failed");
        IOException closeFailure = new IOException("handle close failed");

        IOException actual = assertThrows(IOException.class, () -> SmbStorage.managedOutputStream(
                () -> { throw closeFailure; }, () -> { throw primary; }));

        assertSame(primary, actual);
        assertArrayEquals(new Throwable[]{closeFailure}, actual.getSuppressed());
    }

    @Test void closesUnderlyingOutputAndHandleAndPreservesBothCloseFailures() throws Exception {
        IOException outputFailure = new IOException("stream close failed");
        IOException handleFailure = new IOException("handle close failed");
        AtomicBoolean outputClosed = new AtomicBoolean();
        OutputStream output = new ByteArrayOutputStream() {
            @Override public void close() throws IOException { outputClosed.set(true); throw outputFailure; }
        };
        AtomicBoolean handleClosed = new AtomicBoolean();
        OutputStream managed = SmbStorage.managedOutputStream(() -> { handleClosed.set(true); throw handleFailure; }, () -> output);

        IOException actual = assertThrows(IOException.class, managed::close);

        assertTrue(outputClosed.get());
        assertTrue(handleClosed.get());
        assertSame(outputFailure, actual);
        assertArrayEquals(new Throwable[]{handleFailure}, actual.getSuppressed());
    }

    @Test void closesFileHandleWhenInputStreamInitializationFails() {
        AtomicBoolean handleClosed = new AtomicBoolean();
        IOException primary = new IOException("stream initialization failed");

        IOException actual = assertThrows(IOException.class, () -> SmbStorage.managedInputStream(
                () -> handleClosed.set(true), () -> { throw primary; }));

        assertSame(primary, actual);
        assertTrue(handleClosed.get());
    }

    @Test void closesBothInputStreamAndHandle() throws Exception {
        AtomicBoolean inputClosed = new AtomicBoolean();
        AtomicBoolean handleClosed = new AtomicBoolean();
        InputStream input = new ByteArrayInputStream(new byte[0]) {
            @Override public void close() { inputClosed.set(true); }
        };

        SmbStorage.managedInputStream(() -> handleClosed.set(true), () -> input).close();

        assertTrue(inputClosed.get());
        assertTrue(handleClosed.get());
    }
}
