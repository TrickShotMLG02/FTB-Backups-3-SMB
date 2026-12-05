package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupDownloadResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Optional;

/**
 * A validated archive ready for a caller to restore. Local archives are borrowed; remotely prepared archives
 * and their operation-owned staging directory are removed by {@link #close()}.
 */
public final class PreparedRestoreArchive implements AutoCloseable {
    public enum Source { BORROWED_LOCAL, VERIFIED_REMOTE }

    private final Path archive;
    private final Source source;
    private final Optional<RemoteBackupDownloadResult> downloadResult;
    private final Path ownedDirectory;
    private boolean closed;

    private PreparedRestoreArchive(Path archive, Source source,
                                   Optional<RemoteBackupDownloadResult> downloadResult, Path ownedDirectory) {
        this.archive = Objects.requireNonNull(archive);
        this.source = Objects.requireNonNull(source);
        this.downloadResult = Objects.requireNonNull(downloadResult);
        this.ownedDirectory = ownedDirectory;
    }

    static PreparedRestoreArchive borrowed(Path archive) {
        return new PreparedRestoreArchive(archive, Source.BORROWED_LOCAL, Optional.empty(), null);
    }

    static PreparedRestoreArchive downloaded(Path archive, Path ownedDirectory,
                                               RemoteBackupDownloadResult result) {
        return new PreparedRestoreArchive(archive, Source.VERIFIED_REMOTE, Optional.of(result), ownedDirectory);
    }

    /** Returns the existing local archive or the verified remote copy. */
    public Path archive() { return archive; }

    /** Identifies whether the path is borrowed from FTB or owned by this preparation operation. */
    public Source source() { return source; }

    /** Present only for a remotely retrieved archive and includes its digest and byte-count verification result. */
    public Optional<RemoteBackupDownloadResult> downloadResult() { return downloadResult; }

    /**
     * Removes only files reported by the downloader and the unique directory created for this operation.
     * Borrowed local archives are never modified. If cleanup fails, a later close call may retry it.
     */
    @Override public synchronized void close() throws IOException {
        if (closed || source == Source.BORROWED_LOCAL) {
            closed = true;
            return;
        }

        BasicFileAttributes directoryAttributes;
        try { directoryAttributes = Files.readAttributes(ownedDirectory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { closed = true; return; }
        catch (SecurityException inaccessible) { throw new IOException("Prepared archive staging directory could not be inspected", inaccessible); }
        if (directoryAttributes.isSymbolicLink() || !directoryAttributes.isDirectory())
            throw new IOException("Prepared archive staging directory changed to an unsafe filesystem object");

        RemoteBackupDownloadResult result = downloadResult.orElseThrow();
        IOException failure = null;
        for (Path ownedFile : new Path[]{result.localArchive().orElse(null), result.remainingTemporaryFile().orElse(null)}) {
            if (ownedFile == null) continue;
            Path normalized = ownedFile.toAbsolutePath().normalize();
            if (!ownedDirectory.equals(normalized.getParent())) {
                IOException unsafe = new IOException("Prepared archive cleanup path escaped its operation directory");
                if (failure == null) failure = unsafe; else failure.addSuppressed(unsafe);
                continue;
            }
            try { Files.deleteIfExists(normalized); }
            catch (IOException | SecurityException cleanup) {
                IOException reported = cleanup instanceof IOException io ? io : new IOException("Prepared archive file cleanup was denied", cleanup);
                if (failure == null) failure = reported; else failure.addSuppressed(reported);
            }
        }
        try { Files.deleteIfExists(ownedDirectory); }
        catch (IOException | SecurityException cleanup) {
            IOException reported = cleanup instanceof IOException io ? io : new IOException("Prepared archive directory cleanup was denied", cleanup);
            if (failure == null) failure = reported; else failure.addSuppressed(reported);
        }
        if (failure != null) throw failure;
        closed = true;
    }
}
