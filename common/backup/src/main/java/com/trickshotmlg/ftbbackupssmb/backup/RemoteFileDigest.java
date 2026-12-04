package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.OptionalLong;
import java.util.function.LongConsumer;

/** Small streamed digest primitive shared by publication, retention and on-demand verification. */
record RemoteFileDigest(long bytesRead, String sha256) {
    private static final int BUFFER_SIZE = 64 * 1024;

    static RemoteFileDigest calculate(Storage storage, RemotePath path) throws IOException {
        return calculate(storage, path, ignored -> { });
    }

    static RemoteFileDigest calculate(Storage storage, RemotePath path, LongConsumer progress) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[BUFFER_SIZE];
        long bytesRead = 0;
        boolean streamOpened = false;
        try (InputStream input = storage.openInput(path)) {
            streamOpened = true;
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
                try { bytesRead = Math.addExact(bytesRead, count); }
                catch (ArithmeticException overflow) { throw new IOException("Remote archive byte count overflowed", overflow); }
                progress.accept(bytesRead);
            }
        } catch (IOException failure) {
            throw new ReadFailure("Unable to read the complete remote archive", streamOpened ? OptionalLong.of(bytesRead) : OptionalLong.empty(), failure);
        }
        return new RemoteFileDigest(bytesRead, HexFormat.of().formatHex(digest.digest()));
    }

    /** Copies and hashes one remote stream, rejecting a chunk that would exceed the trusted size limit. */
    static RemoteFileDigest copyTo(Storage storage, RemotePath path, OutputStream output, long maximumBytes)
            throws TransferFailure {
        MessageDigest digest = sha256Digest();
        byte[] buffer = new byte[BUFFER_SIZE];
        long bytesRead = 0;
        long bytesWritten = 0;
        boolean streamOpened = false;
        try (InputStream input = storage.openInput(path)) {
            streamOpened = true;
            int count;
            while (true) {
                long remaining = maximumBytes - bytesRead;
                int readLimit = remaining >= buffer.length ? buffer.length : (int) remaining + 1;
                count = input.read(buffer, 0, readLimit);
                if (count == -1) break;
                long next;
                try { next = Math.addExact(bytesRead, count); }
                catch (ArithmeticException overflow) {
                    throw new TransferFailure(TransferStage.REMOTE_READ, OptionalLong.of(bytesRead), OptionalLong.of(bytesWritten),
                            "Remote byte count overflowed", overflow);
                }
                bytesRead = next;
                if (bytesRead > maximumBytes)
                    throw new TransferFailure(TransferStage.SIZE_LIMIT, OptionalLong.of(bytesRead), OptionalLong.of(bytesWritten),
                            "Remote stream exceeded the recorded archive size", null);
                try { output.write(buffer, 0, count); }
                catch (IOException failure) {
                    throw new TransferFailure(TransferStage.LOCAL_WRITE, OptionalLong.of(bytesRead), OptionalLong.of(bytesWritten),
                            "Unable to write the staged local archive", failure);
                }
                bytesWritten = Math.addExact(bytesWritten, count);
                digest.update(buffer, 0, count);
            }
        } catch (TransferFailure failure) {
            throw failure;
        } catch (IOException failure) {
            if (failure instanceof java.io.InterruptedIOException) Thread.currentThread().interrupt();
            throw new TransferFailure(TransferStage.REMOTE_READ,
                    streamOpened ? OptionalLong.of(bytesRead) : OptionalLong.empty(), OptionalLong.of(bytesWritten),
                    "Unable to read or close the remote archive stream", failure);
        }
        return new RemoteFileDigest(bytesWritten, HexFormat.of().formatHex(digest.digest()));
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static final class ReadFailure extends IOException {
        private final OptionalLong bytesRead;
        ReadFailure(String message, OptionalLong bytesRead, Throwable cause) {
            super(message, cause);
            this.bytesRead = bytesRead;
        }
        OptionalLong bytesRead() { return bytesRead; }
    }

    enum TransferStage { REMOTE_READ, LOCAL_WRITE, SIZE_LIMIT }

    static final class TransferFailure extends IOException {
        private final TransferStage stage;
        private final OptionalLong bytesRead;
        private final OptionalLong bytesWritten;
        TransferFailure(TransferStage stage, OptionalLong bytesRead, OptionalLong bytesWritten, String message, Throwable cause) {
            super(message, cause);
            this.stage = stage;
            this.bytesRead = bytesRead;
            this.bytesWritten = bytesWritten;
        }
        TransferStage stage() { return stage; }
        OptionalLong bytesRead() { return bytesRead; }
        OptionalLong bytesWritten() { return bytesWritten; }
    }
}
