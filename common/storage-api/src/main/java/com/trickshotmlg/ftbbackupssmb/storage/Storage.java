package com.trickshotmlg.ftbbackupssmb.storage;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Objects;

/** Stream-oriented storage operations rooted at a configured remote directory. */
public interface Storage extends AutoCloseable {
    /** Opens a stream owned by the caller. Closing it releases the remote handle. */
    InputStream openInput(RemotePath path) throws StorageException;
    /** Creates or truncates a file; the returned caller-owned stream commits writes on close. */
    OutputStream openOutput(RemotePath path) throws StorageException;
    OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException;
    boolean exists(RemotePath path) throws StorageException;
    Optional<FileMetadata> metadata(RemotePath path) throws StorageException;
    List<FileMetadata> list(RemotePath directory) throws StorageException;
    void createDirectories(RemotePath directory) throws StorageException;
    void delete(RemotePath path) throws StorageException;
    /** Moves a file without replacing an existing target. Atomicity is backend-dependent. */
    void move(RemotePath source, RemotePath target) throws StorageException;
    void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException;
    @Override void close() throws StorageException;

    default void upload(Path local, RemotePath remote) throws StorageException {
        upload(local, remote, false);
    }
    default void upload(Path local, RemotePath remote, boolean overwrite) throws StorageException {
        Objects.requireNonNull(local, "local");
        Objects.requireNonNull(remote, "remote");
        try (InputStream in = java.nio.file.Files.newInputStream(local); OutputStream out = openOutput(remote, overwrite)) { in.transferTo(out); }
        catch (StorageException e) { throw e; }
        catch (java.io.IOException e) { throw new StorageException("Unable to upload file", e); }
    }
    default void download(RemotePath remote, Path local) throws StorageException {
        Objects.requireNonNull(remote, "remote");
        Objects.requireNonNull(local, "local");
        Path parent=local.toAbsolutePath().getParent();
        Path temporary=null;
        try {
            temporary=java.nio.file.Files.createTempFile(parent, ".smb-download-", ".tmp");
            try (InputStream in=openInput(remote); OutputStream out=java.nio.file.Files.newOutputStream(temporary)) { in.transferTo(out); }
            try { java.nio.file.Files.move(temporary,local,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            catch(java.nio.file.AtomicMoveNotSupportedException e) { java.nio.file.Files.move(temporary,local,java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
        } catch (StorageException e) { throw e; }
        catch (java.io.IOException e) { throw new StorageException("Unable to download file", e); }
        finally { if(temporary!=null) try { java.nio.file.Files.deleteIfExists(temporary); } catch(java.io.IOException ignored) { } }
    }
}
