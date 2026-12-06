package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RemoteBackupDownloaderTest {
    @TempDir Path temp;
    private static final RemotePath DIRECTORY = RemotePath.of("downloads");
    private static final Instant CHECKED_AT = Instant.parse("2026-06-01T00:00:00Z");

    @Test void streamsSelectedManagedArchiveOnceAndPublishesValidatedZip() throws Exception {
        byte[] zip = zip("marker-from-selected-backup");
        DownloadStorage storage = setup("backup.zip", zip);
        RemoteBackupEntry selection = select(storage, "backup.zip");
        storage.resetActivity();
        Path destination = Files.createDirectory(temp.resolve("successful"));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selection, destination);

        Path archive = destination.resolve("backup.zip");
        assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, result.status(), result.detail().orElse(""));
        assertTrue(result.zipValidated());
        assertTrue(result.finalized());
        assertEquals(Optional.of(archive), result.localArchive());
        assertEquals((long) zip.length, result.transferredBytes().getAsLong());
        assertEquals(result.expectedSha256(), result.actualSha256());
        assertEquals(digest(zip), result.actualSha256().orElseThrow());
        assertEquals(Optional.of(Instant.parse("2026-05-01T00:00:00Z")), result.recordedCompletedAt());
        assertTrue(result.validatedUncompressedBytes().isPresent());
        assertEquals((long) "marker-from-selected-backup".length(), result.validatedUncompressedBytes().getAsLong());
        assertEquals(CHECKED_AT, result.completedAt());
        assertEquals(1, storage.archiveReads, "download must consume one complete SMB archive stream");
        assertEquals(0, storage.mutations);
        assertEquals(0, storage.closeCount);
        assertArrayEquals(zip, Files.readAllBytes(archive));
        assertEquals(1, ZipArchives.validate(archive, ExtractionLimits.defaults()).files());
        assertEquals(List.of("backup.zip"), localFiles(destination));
    }

    @Test void earlierInventorySelectionIsRevalidatedAndNoFtbIndexIsChanged() throws Exception {
        byte[] zip = zip("selected");
        DownloadStorage storage = setup("backup.zip", zip);
        RemoteBackupEntry selection = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("index-independent"));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selection, destination);

        assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, result.status());
        assertEquals(List.of("backup.zip"), localFiles(destination));
        assertEquals(List.of("downloads/.ftbbackupssmb/owner/" + digest("backup.zip".getBytes()) + ".record", "downloads/backup.zip"),
                storage.files().stream().map(path -> path.replace('\\', '/')).sorted().toList());
        assertEquals(0, storage.mutations);
    }

    @Test void rejectsStaleMissingAndUnmanagedSelectionsWithoutCreatingLocalFiles() throws Exception {
        DownloadStorage storage = setup("backup.zip", zip("valid"));
        RemoteBackupEntry selection = select(storage, "backup.zip");
        Files.delete(storage.resolve(DIRECTORY.resolve("backup.zip")));
        Path destination = Files.createDirectory(temp.resolve("missing"));
        RemoteBackupDownloadResult missing = downloader(storage).download(DIRECTORY, selection, destination);
        assertEquals(RemoteBackupDownloadResult.Status.ARCHIVE_MISSING, missing.status());
        assertTrue(localFiles(destination).isEmpty());

        DownloadStorage unmanagedStorage = new DownloadStorage(temp.resolve("unmanaged"));
        unmanagedStorage.createDirectories(DIRECTORY);
        unmanagedStorage.write(DIRECTORY.resolve("free.zip"), zip("unmanaged"));
        RemoteBackupEntry unmanaged = select(unmanagedStorage, "free.zip");
        RemoteBackupDownloadResult unmanagedResult = downloader(unmanagedStorage).download(DIRECTORY, unmanaged,
                Files.createDirectory(temp.resolve("unmanaged-destination")));
        assertEquals(RemoteBackupDownloadResult.Status.UNMANAGED_ARCHIVE, unmanagedResult.status());
        assertTrue(unmanagedResult.localArchive().isEmpty());
    }

    @Test void rejectsConflictingOrAliasedOwnershipClaims() throws Exception {
        byte[] bytes = zip("alias");
        DownloadStorage storage = setup("Backup.zip", bytes);
        RemoteBackupEntry selection = select(storage, "Backup.zip");
        new BackupOwnershipStore(storage, DIRECTORY, "other").publish(record("other", "backup.zip", bytes));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selection,
                Files.createDirectory(temp.resolve("ambiguous")));

        assertEquals(RemoteBackupDownloadResult.Status.AMBIGUOUS_IDENTITY, result.status());
        assertEquals(0, storage.archiveReads);
    }

    @Test void staleCallerOwnershipCannotAuthorizeDownload() throws Exception {
        byte[] bytes = zip("stale");
        DownloadStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        ManagedBackup forged = new ManagedBackup("owner", RemotePath.of("backup.zip"),
                Instant.parse("2026-01-01T00:00:00Z"), bytes.length, "00".repeat(32));
        RemoteBackupEntry stale = new RemoteBackupEntry(selected.path(), selected.remoteMetadata(), Optional.of(forged),
                selected.status(), selected.integrityStatus());

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, stale,
                Files.createDirectory(temp.resolve("forged")));

        assertEquals(RemoteBackupDownloadResult.Status.OWNERSHIP_UNAVAILABLE, result.status());
        assertEquals(0, storage.archiveReads);
    }

    @Test void incompleteOwnershipScansUnsafeNamesAndTemporaryUploadsAreNotDownloadable() throws Exception {
        byte[] bytes = zip("untrusted metadata");
        DownloadStorage malformed = setup("backup.zip", bytes);
        malformed.write(RemotePath.of(ownerRecordPath("backup.zip")), "not a record".getBytes());
        RemoteBackupInventoryResult incomplete = new RemoteBackupInventory(malformed).scan(DIRECTORY);
        assertFalse(incomplete.complete());
        RemoteBackupEntry unknown = incomplete.entries().stream()
                .filter(entry -> entry.path().equals(DIRECTORY.resolve("backup.zip"))).findFirst().orElseThrow();
        assertEquals(RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN, unknown.status());
        Path malformedDestination = Files.createDirectory(temp.resolve("malformed-ownership"));
        RemoteBackupDownloadResult malformedResult = downloader(malformed).download(DIRECTORY, unknown, malformedDestination);
        assertEquals(RemoteBackupDownloadResult.Status.OWNERSHIP_UNAVAILABLE, malformedResult.status());
        assertEquals(0, malformed.archiveReads);
        assertTrue(localFiles(malformedDestination).isEmpty());

        DownloadStorage temporaryUpload = new DownloadStorage(temp.resolve("temporary-upload"));
        temporaryUpload.createDirectories(DIRECTORY);
        temporaryUpload.write(DIRECTORY.resolve("partial.zip.part"), bytes);
        RemoteBackupEntry part = new RemoteBackupEntry(DIRECTORY.resolve("partial.zip.part"), Optional.empty(),
                Optional.empty(), RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
        Path partDestination = Files.createDirectory(temp.resolve("part-upload"));
        RemoteBackupDownloadResult partResult = downloader(temporaryUpload).download(DIRECTORY, part, partDestination);
        assertEquals(RemoteBackupDownloadResult.Status.INVALID_SELECTION, partResult.status());
        assertEquals(0, temporaryUpload.archiveReads);
        assertTrue(localFiles(partDestination).isEmpty());

        RemoteBackupEntry unsafe = new RemoteBackupEntry(RemotePath.of("downloads/unsafe?.zip"), Optional.empty(),
                Optional.empty(), RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
        RemoteBackupDownloadResult unsafeResult = downloader(temporaryUpload).download(DIRECTORY, unsafe,
                Files.createDirectory(temp.resolve("unsafe-name")));
        assertEquals(RemoteBackupDownloadResult.Status.INVALID_SELECTION, unsafeResult.status());
        assertEquals(0, temporaryUpload.archiveReads);
    }

    @Test void failedOwnershipEnumerationPreservesStorageFailureDetails() throws Exception {
        DownloadStorage storage = setup("backup.zip", zip("denied listing"));
        RemoteBackupEntry selection = select(storage, "backup.zip");
        storage.failOwnershipListing = true;
        Path destination = Files.createDirectory(temp.resolve("denied-listing"));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selection, destination);

        assertEquals(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, result.status());
        assertEquals(Optional.of(StorageException.Kind.PERMISSION_DENIED), result.storageFailure());
        assertEquals(0, storage.archiveReads);
        assertTrue(localFiles(destination).isEmpty());
    }

    @Test void sameSizeReplacementAndRecordedSizeMismatchDoNotPublishFinalFiles() throws Exception {
        byte[] original = zip("same-length-content");
        DownloadStorage storage = setup("backup.zip", original);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        byte[] replacement = original.clone();
        replacement[replacement.length - 1] ^= 1;
        storage.write(DIRECTORY.resolve("backup.zip"), replacement);
        Path sameSizeDestination = Files.createDirectory(temp.resolve("same-size"));
        RemoteBackupDownloadResult sameSize = downloader(storage).download(DIRECTORY, selected, sameSizeDestination);
        assertEquals(RemoteBackupDownloadResult.Status.DIGEST_MISMATCH, sameSize.status());
        assertTrue(localFiles(sameSizeDestination).isEmpty());

        DownloadStorage shorter = setup("short.zip", original);
        RemoteBackupEntry shortSelection = select(shorter, "short.zip");
        shorter.write(DIRECTORY.resolve("short.zip"), Arrays.copyOf(original, original.length - 1));
        Path sizeDestination = Files.createDirectory(temp.resolve("size-mismatch"));
        RemoteBackupDownloadResult sizeMismatch = downloader(shorter).download(DIRECTORY, shortSelection, sizeDestination);
        assertEquals(RemoteBackupDownloadResult.Status.SIZE_MISMATCH, sizeMismatch.status());
        assertEquals(0, shorter.archiveReads);
        assertTrue(localFiles(sizeDestination).isEmpty());
    }

    @Test void truncatedAndOversizedStreamsAreAbortedAndStagingIsRemoved() throws Exception {
        byte[] bytes = zip("streamed");
        DownloadStorage truncated = setup("backup.zip", bytes);
        RemoteBackupEntry selection = select(truncated, "backup.zip");
        truncated.streamOverride = Arrays.copyOf(bytes, bytes.length - 2);
        Path truncatedDestination = Files.createDirectory(temp.resolve("truncated"));
        RemoteBackupDownloadResult shortResult = downloader(truncated).download(DIRECTORY, selection, truncatedDestination);
        assertEquals(RemoteBackupDownloadResult.Status.SIZE_MISMATCH, shortResult.status());
        assertEquals((long) bytes.length - 2, shortResult.transferredBytes().getAsLong());
        assertTrue(localFiles(truncatedDestination).isEmpty());

        DownloadStorage oversized = setup("backup.zip", bytes);
        RemoteBackupEntry oversizedSelection = select(oversized, "backup.zip");
        oversized.streamOverride = Arrays.copyOf(bytes, bytes.length + 20);
        Path oversizedDestination = Files.createDirectory(temp.resolve("oversized"));
        RemoteBackupDownloadResult longResult = downloader(oversized).download(DIRECTORY, oversizedSelection, oversizedDestination);
        assertEquals(RemoteBackupDownloadResult.Status.SIZE_MISMATCH, longResult.status());
        assertEquals(bytes.length + 1L, longResult.transferredBytes().getAsLong(), "only one byte beyond the limit is read to detect overflow");
        assertTrue(localFiles(oversizedDestination).isEmpty());
        assertFalse(longResult.zipValidated());
    }

    @Test void matchingDigestDoesNotBypassZipValidation() throws Exception {
        byte[] notZip = "this is not a ZIP".getBytes();
        DownloadStorage storage = setup("invalid.zip", notZip);
        RemoteBackupEntry selected = select(storage, "invalid.zip");
        Path destination = Files.createDirectory(temp.resolve("invalid-zip"));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.ZIP_INVALID, result.status());
        assertEquals(digest(notZip), result.actualSha256().orElseThrow());
        assertFalse(result.zipValidated());
        assertTrue(localFiles(destination).isEmpty());
    }

    @Test void existingFilesDirectoriesAndInvalidDestinationsAreNeverReplaced() throws Exception {
        byte[] zip = zip("destination");
        DownloadStorage storage = setup("backup.zip", zip);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("collision"));
        Path existing = destination.resolve("backup.zip");
        Files.writeString(existing, "keep this file");

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, result.status());
        assertEquals("keep this file", Files.readString(existing));
        assertEquals(0, storage.archiveReads);
        assertTrue(localFiles(temp.resolve("missing-directory")).isEmpty());
        RemoteBackupDownloadResult invalidDirectory = downloader(storage).download(DIRECTORY, selected, temp.resolve("missing-directory"));
        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_INVALID, invalidDirectory.status());

        Path directoryCollision = Files.createDirectory(temp.resolve("directory-collision"));
        Files.createDirectory(directoryCollision.resolve("backup.zip"));
        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS,
                downloader(storage).download(DIRECTORY, selected, directoryCollision).status());
    }

    @Test void destinationCreatedDuringTransferWinsAndRemainsUntouched() throws Exception {
        byte[] bytes = zip("racing destination");
        DownloadStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("race"));
        Path finalPath = destination.resolve("backup.zip");
        storage.onArchiveRead = () -> {
            try { Files.writeString(finalPath, "created by another operation"); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        };

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, result.status());
        assertEquals("created by another operation", Files.readString(finalPath));
        assertEquals(List.of("backup.zip"), localFiles(destination));
        assertEquals(1, storage.archiveReads);
    }

    @Test void remoteReadAndCloseFailuresDoNotPublishAndReleaseNamespaceCoordination() throws Exception {
        byte[] bytes = zip("read failure");
        DownloadStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("read-failure"));
        storage.failRead = true;
        RemoteBackupDownloadResult readFailure = downloader(storage).download(DIRECTORY, selected, destination);
        assertEquals(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, readFailure.status());
        assertTrue(localFiles(destination).isEmpty());

        storage.failRead = false;
        storage.failRemoteClose = true;
        RemoteBackupDownloadResult closeFailure = downloader(storage).download(DIRECTORY, selected, destination);
        assertEquals(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, closeFailure.status());
        assertTrue(localFiles(destination).isEmpty());
        storage.failRemoteClose = false;
        assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED,
                downloader(storage).download(DIRECTORY, selected, destination).status());
        assertEquals(0, storage.closeCount);
    }

    @Test void detectableRemoteChangeDuringTransferPreventsFinalization() throws Exception {
        byte[] bytes = zip("read original");
        DownloadStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("remote-change"));
        byte[] replacement = bytes.clone();
        replacement[replacement.length - 1] ^= 1;
        storage.afterArchiveStream = () -> {
            try {
                storage.write(DIRECTORY.resolve("backup.zip"), replacement);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        };

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, result.status());
        assertTrue(localFiles(destination).isEmpty());
        assertArrayEquals(replacement, Files.readAllBytes(storage.resolve(DIRECTORY.resolve("backup.zip"))));
    }

    @Test void ownershipConflictIntroducedDuringTransferPreventsFinalization() throws Exception {
        byte[] bytes = zip("ownership changes");
        DownloadStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = select(storage, "backup.zip");
        storage.afterArchiveStream = () -> {
            try { new BackupOwnershipStore(storage, DIRECTORY, "other").publish(record("other", "backup.zip", bytes)); }
            catch (Exception failure) { throw new RuntimeException(failure); }
        };
        Path destination = Files.createDirectory(temp.resolve("ownership-change"));

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.AMBIGUOUS_IDENTITY, result.status());
        assertTrue(localFiles(destination).isEmpty());
    }

    @Test void interruptedRemoteReadIsReportedAndInterruptionIsPreserved() throws Exception {
        DownloadStorage storage = setup("backup.zip", zip("interrupt"));
        RemoteBackupEntry selected = select(storage, "backup.zip");
        storage.interruptRead = true;
        Path destination = Files.createDirectory(temp.resolve("interrupted"));
        try {
            RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);
            assertEquals(RemoteBackupDownloadResult.Status.TRANSFER_FAILED, result.status());
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(localFiles(destination).isEmpty());
        } finally { Thread.interrupted(); }
    }

    @Test void concurrentDownloadsToOneFinalPathNeverOverwriteTheWinner() throws Exception {
        byte[] bytes = zip("concurrent");
        RemotePath firstDirectory = RemotePath.of("concurrent-a");
        RemotePath candidate = RemotePath.of("concurrent-b");
        for (int i = 0; BackupNamespaceLock.lockFor(firstDirectory) == BackupNamespaceLock.lockFor(candidate); i++)
            candidate = RemotePath.of("concurrent-b-" + i);
        RemotePath secondDirectory = candidate;
        DownloadStorage first = setup(firstDirectory, "backup.zip", bytes);
        DownloadStorage second = setup(secondDirectory, "backup.zip", bytes);
        RemoteBackupEntry firstSelection = select(first, firstDirectory, "backup.zip");
        RemoteBackupEntry secondSelection = select(second, secondDirectory, "backup.zip");
        CyclicBarrier bothStreamsOpen = new CyclicBarrier(2);
        first.afterArchiveStream = () -> await(bothStreamsOpen);
        second.afterArchiveStream = () -> await(bothStreamsOpen);
        Path destination = Files.createDirectory(temp.resolve("concurrent-destination"));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<RemoteBackupDownloadResult> firstResult = executor.submit(() -> downloader(first).download(firstDirectory, firstSelection, destination));
            Future<RemoteBackupDownloadResult> secondResult = executor.submit(() -> downloader(second).download(secondDirectory, secondSelection, destination));
            List<RemoteBackupDownloadResult.Status> statuses = List.of(firstResult.get(20, TimeUnit.SECONDS).status(), secondResult.get(20, TimeUnit.SECONDS).status());
            assertEquals(1, statuses.stream().filter(status -> status == RemoteBackupDownloadResult.Status.DOWNLOADED).count());
            assertEquals(1, statuses.stream().filter(status -> status == RemoteBackupDownloadResult.Status.DESTINATION_EXISTS).count());
            assertArrayEquals(bytes, Files.readAllBytes(destination.resolve("backup.zip")));
            assertEquals(List.of("backup.zip"), localFiles(destination));
        } finally { executor.shutdownNow(); }
    }

    @Test void localSymbolicLinkDestinationsAreNotFollowedWhenSupported() throws Exception {
        DownloadStorage storage = setup("backup.zip", zip("link"));
        RemoteBackupEntry selected = select(storage, "backup.zip");
        Path destination = Files.createDirectory(temp.resolve("symlink-destination"));
        Path target = temp.resolve("outside.bin");
        Files.writeString(target, "preserve");
        Path link = destination.resolve("backup.zip");
        try { Files.createSymbolicLink(link, target); }
        catch (UnsupportedOperationException | IOException | SecurityException unavailable) { return; }

        RemoteBackupDownloadResult result = downloader(storage).download(DIRECTORY, selected, destination);

        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, result.status());
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("preserve", Files.readString(target));

        Files.delete(link);
        Path danglingTarget = temp.resolve("not-created-target");
        Files.createSymbolicLink(link, danglingTarget);
        RemoteBackupDownloadResult dangling = downloader(storage).download(DIRECTORY, selected, destination);
        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, dangling.status());
        assertTrue(Files.isSymbolicLink(link));
        assertFalse(Files.exists(danglingTarget));

        Path directoryLink = temp.resolve("destination-directory-link");
        Files.createSymbolicLink(directoryLink, destination);
        RemoteBackupDownloadResult linkedDirectory = downloader(storage).download(DIRECTORY, selected, directoryLink);
        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_INVALID, linkedDirectory.status());
    }

    private RemoteBackupDownloader downloader(DownloadStorage storage) {
        return new RemoteBackupDownloader(storage, Clock.fixed(CHECKED_AT, ZoneOffset.UTC));
    }

    private DownloadStorage setup(String name, byte[] bytes) throws Exception {
        return setup(DIRECTORY, name, bytes);
    }

    private DownloadStorage setup(RemotePath directory, String name, byte[] bytes) throws Exception {
        DownloadStorage storage = new DownloadStorage(temp.resolve(UUID.randomUUID().toString()));
        storage.createDirectories(directory);
        storage.write(directory.resolve(name), bytes);
        new BackupOwnershipStore(storage, directory, "owner").publish(record("owner", name, bytes));
        storage.resetActivity();
        return storage;
    }

    private static RemoteBackupEntry select(DownloadStorage storage, String name) {
        return select(storage, DIRECTORY, name);
    }

    private static RemoteBackupEntry select(DownloadStorage storage, RemotePath directory, String name) {
        return new RemoteBackupInventory(storage).scan(directory).entries().stream()
                .filter(entry -> entry.path().equals(directory.resolve(name))).findFirst().orElseThrow();
    }

    private static ManagedBackup record(String owner, String name, byte[] bytes) throws Exception {
        return new ManagedBackup(owner, RemotePath.of(name), Instant.parse("2026-05-01T00:00:00Z"), bytes.length, digest(bytes));
    }

    private static byte[] zip(String marker) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("world/marker.txt"));
            zip.write(marker.getBytes());
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static List<String> localFiles(Path directory) throws IOException {
        if (!Files.exists(directory)) return List.of();
        try (var files = Files.list(directory)) {
            return files.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static String ownerRecordPath(String archive) throws Exception {
        String hash = digest(archive.getBytes());
        return "downloads/.ftbbackupssmb/owner/" + hash + ".record";
    }

    private static void await(CyclicBarrier barrier) {
        try { barrier.await(10, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
        catch (BrokenBarrierException | TimeoutException failure) { throw new RuntimeException(failure); }
    }

    private static final class DownloadStorage extends BackupServiceTest.TestStorage {
        int archiveReads;
        int mutations;
        int closeCount;
        boolean failRead;
        boolean interruptRead;
        boolean failRemoteClose;
        boolean failOwnershipListing;
        byte[] streamOverride;
        Runnable onArchiveRead;
        Runnable afterArchiveStream;

        DownloadStorage(Path path) throws IOException { super(path); }
        void resetActivity() { archiveReads = 0; mutations = 0; }

        @Override public InputStream openInput(RemotePath path) throws StorageException {
            if (path.toString().endsWith(".zip")) {
                archiveReads++;
                if (onArchiveRead != null) { Runnable action = onArchiveRead; onArchiveRead = null; action.run(); }
                if (failRead) return new InputStream() {
                    private boolean returned;
                    @Override public int read() throws IOException {
                        if (!returned) { returned = true; return 10; }
                        throw new IOException("injected remote read failure");
                    }
                };
                if (interruptRead) return new InputStream() {
                    @Override public int read() throws IOException { throw new InterruptedIOException("injected interruption"); }
                };
                InputStream source = streamOverride == null ? super.openInput(path) : new ByteArrayInputStream(streamOverride);
                if (failRemoteClose || afterArchiveStream != null) return new FilterInputStream(source) {
                    @Override public void close() throws IOException {
                        super.close();
                        if (afterArchiveStream != null) { Runnable action = afterArchiveStream; afterArchiveStream = null; action.run(); }
                        if (failRemoteClose) throw new IOException("injected remote close failure");
                    }
                };
                return source;
            }
            return super.openInput(path);
        }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            if (failOwnershipListing && path.equals(DIRECTORY.resolve(".ftbbackupssmb")))
                throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "ownership listing denied", null);
            return super.list(path);
        }
        @Override public void createDirectories(RemotePath path) throws StorageException { mutations++; super.createDirectories(path); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException { mutations++; return super.openOutput(path, overwrite); }
        @Override public void delete(RemotePath path) throws StorageException { mutations++; super.delete(path); }
        @Override public void move(RemotePath from, RemotePath to, boolean overwrite) throws StorageException { mutations++; super.move(from, to, overwrite); }
        @Override public void close() { closeCount++; }
    }
}
