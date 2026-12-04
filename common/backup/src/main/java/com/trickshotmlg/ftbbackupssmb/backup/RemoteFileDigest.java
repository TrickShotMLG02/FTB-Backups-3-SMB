package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import java.io.IOException;
import java.io.InputStream;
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
}
