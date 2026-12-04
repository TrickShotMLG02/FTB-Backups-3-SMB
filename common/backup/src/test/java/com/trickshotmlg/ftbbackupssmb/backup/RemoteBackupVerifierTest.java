package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RemoteBackupVerifierTest {
    @TempDir Path temp;
    private static final RemotePath DIRECTORY = RemotePath.of("archives");
    private static final Instant CHECKED_AT = Instant.parse("2026-05-01T00:00:00Z");

    @Test void streamsSelectedManagedArchiveAndReportsBothDigestsAndSizes() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid archive bytes".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, result.status());
        assertEquals(Optional.of("owner"), result.ownerId());
        assertEquals(selected.ownership().orElseThrow().size(), result.expectedSizeBytes().getAsLong());
        assertEquals(selected.ownership().orElseThrow().size(), result.actualStreamedSizeBytes().getAsLong());
        assertEquals(selected.ownership().orElseThrow().sha256(), result.expectedSha256().orElseThrow());
        assertEquals(result.expectedSha256(), result.actualSha256());
        assertEquals(CHECKED_AT, result.checkedAt());
        assertEquals(1, storage.archiveReads);
        assertEquals(0, storage.mutations);
        assertEquals(0, storage.closeCount);
    }

    @Test void detectsSameSizeContentReplacementByDigest() throws Exception {
        byte[] original = "abcdefgh".getBytes();
        TrackingStorage storage = setup("backup.zip", original);
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.write(DIRECTORY.resolve("backup.zip"), "ABCDEFGH".getBytes());
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.DIGEST_MISMATCH, result.status());
        assertEquals(original.length, result.actualStreamedSizeBytes().getAsLong());
        assertNotEquals(result.expectedSha256(), result.actualSha256());
    }

    @Test void rejectsMetadataSizeMismatchWithoutReadingArchiveContents() throws Exception {
        TrackingStorage storage = setup("backup.zip", "actual".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.write(DIRECTORY.resolve("backup.zip"), "different size".getBytes());
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.SIZE_MISMATCH, result.status());
        assertTrue(result.actualStreamedSizeBytes().isEmpty());
        assertTrue(result.actualSha256().isEmpty());
        assertEquals(0, storage.archiveReads);
    }

    @Test void streamedLengthIsComparedEvenWhenRemoteMetadataClaimsTheRecordedSize() throws Exception {
        byte[] original = "recorded".getBytes();
        TrackingStorage shorterStorage = setup("short.zip", original);
        RemoteBackupEntry shortSelection = entry(shorterStorage, "short.zip");
        shorterStorage.archiveOverride = "short".getBytes();
        RemoteBackupVerificationResult shorter = verifier(shorterStorage).verify(DIRECTORY, shortSelection);
        assertEquals(RemoteBackupVerificationResult.Status.SIZE_MISMATCH, shorter.status());
        assertEquals((long) "short".length(), shorter.actualStreamedSizeBytes().getAsLong());

        TrackingStorage longerStorage = setup("long.zip", original);
        RemoteBackupEntry longSelection = entry(longerStorage, "long.zip");
        longerStorage.archiveOverride = "recorded plus".getBytes();
        RemoteBackupVerificationResult longer = verifier(longerStorage).verify(DIRECTORY, longSelection);
        assertEquals(RemoteBackupVerificationResult.Status.SIZE_MISMATCH, longer.status());
        assertEquals((long) "recorded plus".length(), longer.actualStreamedSizeBytes().getAsLong());
    }

    @Test void staleInventorySelectionDoesNotSelectAnOtherArchiveOrBecomeVerified() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        Files.delete(storage.resolve(DIRECTORY.resolve("backup.zip")));

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, result.status());
        assertTrue(result.actualSha256().isEmpty());
        assertTrue(result.actualStreamedSizeBytes().isEmpty());
    }

    @Test void refusesUnmanagedAndIncompleteArchiveSelections() throws Exception {
        TrackingStorage storage = new TrackingStorage(temp.resolve("remote"));
        storage.createDirectories(DIRECTORY);
        storage.reset();
        storage.write(DIRECTORY.resolve("unmanaged.zip"), new byte[]{1, 2});
        storage.write(DIRECTORY.resolve("upload.zip.part"), new byte[]{3});
        storage.reset();
        RemoteBackupInventory inventory = new RemoteBackupInventory(storage);
        RemoteBackupEntry unmanaged = inventory.scan(DIRECTORY).entries().getFirst();

        assertEquals(RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                verifier(storage).verify(DIRECTORY, unmanaged).status());
        RemoteBackupEntry temporary = new RemoteBackupEntry(DIRECTORY.resolve("upload.zip.part"), Optional.empty(),
                Optional.empty(), RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
        assertEquals(RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                verifier(storage).verify(DIRECTORY, temporary).status());
        assertEquals(0, storage.archiveReads);
        assertEquals(0, storage.mutations);
    }

    @Test void refusesNestedAndPortableUnsafeSelectionsBeforeReadingContents() throws Exception {
        TrackingStorage storage = new TrackingStorage(temp.resolve("remote"));
        storage.createDirectories(DIRECTORY);
        storage.reset();
        RemoteBackupVerifier verifier = verifier(storage);
        for (String value : List.of("nested/backup.zip", "Backup.zip.")) {
            RemotePath selectedPath = DIRECTORY.resolve(value);
            RemoteBackupEntry selection = new RemoteBackupEntry(selectedPath, Optional.empty(), Optional.empty(),
                    RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
            assertEquals(RemoteBackupVerificationResult.Status.INVALID_SELECTION,
                    verifier.verify(DIRECTORY, selection).status(), value);
        }
        assertEquals(0, storage.archiveReads);
        assertEquals(0, storage.mutations);
    }

    @Test void missingAndUnlistedSelectionsAreDistinguishedWithoutHashing() throws Exception {
        TrackingStorage missingStorage = new TrackingStorage(temp.resolve("missing"));
        missingStorage.createDirectories(DIRECTORY);
        missingStorage.reset();
        RemoteBackupEntry missingSelection = unmanagedSelection("missing.zip");
        assertEquals(RemoteBackupVerificationResult.Status.ARCHIVE_MISSING,
                verifier(missingStorage).verify(DIRECTORY, missingSelection).status());

        TrackingStorage unlistedStorage = new TrackingStorage(temp.resolve("unlisted"));
        unlistedStorage.createDirectories(DIRECTORY);
        unlistedStorage.write(DIRECTORY.resolve("unlisted.zip"), new byte[]{1, 2});
        unlistedStorage.hideArchivesFromListing = true;
        unlistedStorage.reset();
        assertEquals(RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                verifier(unlistedStorage).verify(DIRECTORY, unmanagedSelection("unlisted.zip")).status());
        assertEquals(0, unlistedStorage.archiveReads);
        assertEquals(0, unlistedStorage.mutations);
    }

    @Test void caseEquivalentListedArchiveCannotBeSelectedByAnotherSpelling() throws Exception {
        byte[] bytes = "content".getBytes();
        TrackingStorage storage = new TrackingStorage(temp.resolve("alias"));
        storage.createDirectories(DIRECTORY);
        storage.write(DIRECTORY.resolve("backup.zip"), bytes);
        ManagedBackup claim = record("owner", "Backup.zip", bytes);
        new BackupOwnershipStore(storage, DIRECTORY, "owner").publish(claim);
        RemoteBackupEntry selection = new RemoteBackupEntry(DIRECTORY.resolve("Backup.zip"), Optional.empty(),
                Optional.of(claim), RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selection);

        assertEquals(RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY, result.status());
        assertEquals(0, storage.archiveReads);
        assertEquals(0, storage.mutations);
    }

    @Test void directoryAtSelectedArchivePathIsNotReadAsAFile() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selection = entry(storage, "backup.zip");
        Files.delete(storage.resolve(DIRECTORY.resolve("backup.zip")));
        Files.createDirectory(storage.resolve(DIRECTORY.resolve("backup.zip")));
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selection);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, result.status());
        assertEquals(0, storage.archiveReads);
    }

    @Test void unknownRemoteSizeStillRequiresCompleteStreamDigestAndByteCount() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selection = entry(storage, "backup.zip");
        storage.reportUnknownArchiveSize = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selection);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, result.status());
        assertEquals((long) "valid".length(), result.actualStreamedSizeBytes().getAsLong());
        assertEquals(result.expectedSha256(), result.actualSha256());
    }

    @Test void rejectsCallerSuppliedStaleOwnershipAndAmbiguousCrossOwnerClaims() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        ManagedBackup forged = new ManagedBackup("owner", RemotePath.of("backup.zip"),
                Instant.parse("2026-01-01T00:00:00Z"), selected.ownership().orElseThrow().size(), "00".repeat(32));
        RemoteBackupEntry stale = new RemoteBackupEntry(selected.path(), selected.remoteMetadata(), Optional.of(forged),
                selected.status(), selected.integrityStatus());
        assertEquals(RemoteBackupVerificationResult.Status.OWNERSHIP_UNAVAILABLE,
                verifier(storage).verify(DIRECTORY, stale).status());

        new BackupOwnershipStore(storage, DIRECTORY, "other").publish(record("other", "backup.zip", "valid".getBytes()));
        assertEquals(RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY,
                verifier(storage).verify(DIRECTORY, selected).status());
    }

    @Test void missingArchiveIsReportedWithoutChangingBorrowedStorage() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        Files.delete(storage.resolve(DIRECTORY.resolve("backup.zip")));
        List<String> filesBefore = storage.files();
        storage.reset();

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.ARCHIVE_MISSING, result.status());
        assertEquals(filesBefore, storage.files());
        assertEquals(0, storage.mutations);
        assertEquals(0, storage.closeCount);
    }

    @Test void readFailureIsExplicitAndLaterVerificationCanReuseTheNamespace() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.failArchiveRead = true;

        RemoteBackupVerificationResult failed = verifier(storage).verify(DIRECTORY, selected);
        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, failed.status());
        assertTrue(failed.actualSha256().isEmpty());
        assertTrue(failed.actualStreamedSizeBytes().isPresent());

        storage.failArchiveRead = false;
        assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, verifier(storage).verify(DIRECTORY, selected).status());
    }

    @Test void ownershipReadFailureDoesNotReadArchiveContents() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.failOwnerRead = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, result.status());
        assertEquals(StorageException.Kind.PERMISSION_DENIED, result.storageFailure().orElseThrow());
        assertEquals(0, storage.archiveReads);
        assertEquals(0, storage.mutations);
    }

    @Test void streamCloseFailureIsNotReportedAsVerified() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.failArchiveClose = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, result.status());
        assertTrue(result.actualStreamedSizeBytes().isPresent());
        assertTrue(result.actualSha256().isEmpty());
        assertEquals(0, storage.closeCount);
    }

    @Test void ownershipConflictIntroducedDuringStreamPreventsSuccessfulResult() throws Exception {
        byte[] bytes = "valid".getBytes();
        TrackingStorage storage = setup("backup.zip", bytes);
        RemoteBackupEntry selected = entry(storage, "backup.zip");
        storage.addConflictingClaimAfterArchiveRead = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selected);

        assertEquals(RemoteBackupVerificationResult.Status.AMBIGUOUS_IDENTITY, result.status());
        assertNotEquals(RemoteBackupVerificationResult.Status.VERIFIED, result.status());
    }

    @Test void detectableRemoteMetadataChangeDuringStreamPreventsSuccess() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selection = entry(storage, "backup.zip");
        storage.touchArchiveAfterRead = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selection);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, result.status());
        assertEquals("Archive metadata changed during verification", result.detail().orElseThrow());
    }

    @Test void archiveOpenFailurePreservesStorageFailureInformation() throws Exception {
        TrackingStorage storage = setup("backup.zip", "valid".getBytes());
        RemoteBackupEntry selection = entry(storage, "backup.zip");
        storage.failArchiveOpen = true;

        RemoteBackupVerificationResult result = verifier(storage).verify(DIRECTORY, selection);

        assertEquals(RemoteBackupVerificationResult.Status.VERIFICATION_FAILED, result.status());
        assertEquals(StorageException.Kind.PERMISSION_DENIED, result.storageFailure().orElseThrow());
        assertTrue(result.actualStreamedSizeBytes().isEmpty());
    }

    private RemoteBackupVerifier verifier(TrackingStorage storage) {
        return new RemoteBackupVerifier(storage, Clock.fixed(CHECKED_AT, ZoneOffset.UTC));
    }

    private TrackingStorage setup(String name, byte[] bytes) throws Exception {
        TrackingStorage storage = new TrackingStorage(temp.resolve(UUID.randomUUID().toString()));
        storage.createDirectories(DIRECTORY);
        storage.write(DIRECTORY.resolve(name), bytes);
        new BackupOwnershipStore(storage, DIRECTORY, "owner").publish(record("owner", name, bytes));
        storage.reset();
        return storage;
    }

    private static RemoteBackupEntry entry(TrackingStorage storage, String name) {
        return new RemoteBackupInventory(storage).scan(DIRECTORY).entries().stream()
                .filter(item -> item.path().equals(DIRECTORY.resolve(name))).findFirst().orElseThrow();
    }

    private static RemoteBackupEntry unmanagedSelection(String name) {
        return new RemoteBackupEntry(DIRECTORY.resolve(name), Optional.empty(), Optional.empty(),
                RemoteBackupEntry.Status.UNMANAGED, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED);
    }

    private static ManagedBackup record(String owner, String name, byte[] bytes) throws Exception {
        return new ManagedBackup(owner, RemotePath.of(name), Instant.parse("2026-04-01T00:00:00Z"), bytes.length,
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }

    private static final class TrackingStorage extends BackupServiceTest.TestStorage {
        int archiveReads;
        int mutations;
        int closeCount;
        boolean failArchiveRead;
        boolean failOwnerRead;
        boolean failArchiveClose;
        boolean failArchiveOpen;
        boolean touchArchiveAfterRead;
        boolean reportUnknownArchiveSize;
        boolean addConflictingClaimAfterArchiveRead;
        byte[] archiveOverride;
        boolean hideArchivesFromListing;

        TrackingStorage(Path path) throws IOException { super(path); }
        void reset() { archiveReads = 0; mutations = 0; }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            if (path.toString().endsWith(".zip")) {
                archiveReads++;
                if (failArchiveOpen) throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "archive denied", null);
                if (failArchiveRead) {
                    return new InputStream() {
                        private boolean sent;
                        @Override public int read() throws IOException {
                            if (!sent) { sent = true; return 42; }
                            throw new IOException("injected archive read failure");
                        }
                    };
                }
                if (archiveOverride != null) return new ByteArrayInputStream(archiveOverride);
                if (addConflictingClaimAfterArchiveRead) return new FilterInputStream(super.openInput(path)) {
                    @Override public void close() throws IOException {
                        super.close();
                        addConflictingClaimAfterArchiveRead = false;
                        try {
                            new BackupOwnershipStore(TrackingStorage.this, DIRECTORY, "other")
                                    .publish(record("other", "backup.zip", "conflict".getBytes()));
                        } catch (Exception failure) {
                            throw new IOException(failure);
                        }
                    }
                };
                if (touchArchiveAfterRead) return new FilterInputStream(super.openInput(path)) {
                    @Override public void close() throws IOException {
                        super.close();
                        Files.setLastModifiedTime(resolve(path), FileTime.from(Instant.now().plusSeconds(5)));
                    }
                };
                if (failArchiveClose) return new FilterInputStream(super.openInput(path)) {
                    @Override public void close() throws IOException {
                        super.close();
                        throw new IOException("injected archive close failure");
                    }
                };
            }
            if (failOwnerRead && path.toString().endsWith(".record"))
                throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "ownership access denied", null);
            return super.openInput(path);
        }
        @Override public Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            Optional<FileMetadata> found = super.metadata(path);
            if (reportUnknownArchiveSize && path.toString().endsWith(".zip") && found.isPresent()) {
                FileMetadata value = found.orElseThrow();
                return Optional.of(new FileMetadata(value.path(), value.directory(), -1, value.modifiedAt()));
            }
            return found;
        }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            List<FileMetadata> entries = super.list(path);
            return hideArchivesFromListing && path.equals(DIRECTORY)
                    ? entries.stream().filter(entry -> !entry.path().toString().endsWith(".zip")).toList()
                    : entries;
        }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException { mutations++; return super.openOutput(path, overwrite); }
        @Override public void createDirectories(RemotePath path) throws StorageException { mutations++; super.createDirectories(path); }
        @Override public void delete(RemotePath path) throws StorageException { mutations++; super.delete(path); }
        @Override public void move(RemotePath from, RemotePath to, boolean overwrite) throws StorageException { mutations++; super.move(from, to, overwrite); }
        @Override public void close() { closeCount++; }
    }
}
