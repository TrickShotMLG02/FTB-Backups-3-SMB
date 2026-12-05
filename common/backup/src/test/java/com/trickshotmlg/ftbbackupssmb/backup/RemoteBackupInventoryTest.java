package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class RemoteBackupInventoryTest {
    @TempDir Path temp;

    @Test void listsManagedAndUnmanagedArchivesInStableTrustedTimestampOrder() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/old.zip"), new byte[3]);
        storage.write(RemotePath.of("archives/new.zip"), new byte[5]);
        storage.write(RemotePath.of("archives/other.zip"), new byte[2]);
        storage.write(RemotePath.of("archives/readme.txt"), new byte[4]);
        storage.write(RemotePath.of("archives/upload.zip.part"), new byte[1]);
        ManagedBackup old = record("one", "old.zip", "2026-01-01T00:00:00Z", 3);
        ManagedBackup newest = record("two", "new.zip", "2026-01-03T00:00:00Z", 5);
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "one").publish(old);
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "two").publish(newest);
        storage.write(RemotePath.of("archives/.ftbbackupssmb/one/.pending.record.part"), new byte[]{1, 2});

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertTrue(result.complete(), result.diagnostics().toString());
        assertEquals(List.of("new.zip", "old.zip", "other.zip"), result.entries().stream().map(e -> name(e.path())).toList());
        assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, result.entries().get(0).status());
        assertEquals(newest, result.entries().get(0).ownership().orElseThrow());
        assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, result.entries().get(0).status());
        assertEquals(RemoteBackupEntry.Status.UNMANAGED, result.entries().get(2).status());
        assertTrue(result.entries().stream().allMatch(e -> e.integrityStatus() == RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
        assertTrue(result.entries().get(0).filesystemModifiedAt().isPresent());
        assertTrue(result.entries().stream().noneMatch(e -> name(e.path()).endsWith(".part")));
    }

    @Test void reportsStaleAndSizeMismatchedRecordsWithoutRepairingThem() throws Exception {
        var storage = new TrackingStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/changed.zip"), new byte[8]);
        storage.write(RemotePath.of("archives/missing.zip"), new byte[6]);
        var store = new BackupOwnershipStore(storage, RemotePath.of("archives"), "owner");
        store.publish(record("owner", "changed.zip", "2026-01-01T00:00:00Z", 7));
        store.publish(record("owner", "missing.zip", "2026-01-02T00:00:00Z", 6));
        Files.delete(storage.resolve(RemotePath.of("archives/missing.zip")));
        List<String> before = storage.files();
        storage.resetActivity();

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertTrue(result.complete(), result.diagnostics().toString());
        assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MISMATCH, find(result, "changed.zip").status());
        assertEquals(RemoteBackupEntry.Status.MISSING_ARCHIVE, find(result, "missing.zip").status());
        assertTrue(find(result, "missing.zip").ownership().isPresent());
        assertEquals(before, storage.files());
        assertEquals(2, store.list().size());
        assertEquals(0, storage.mutations);
        assertEquals(0, storage.archiveReads);
        assertTrue(storage.metadataReads > 0);
        assertEquals(0, storage.closeCount);
    }

    @Test void conflictingOwnersAndCaseAliasesAreNeverChosenArbitrarily() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/Backup.zip"), new byte[4]);
        storage.write(RemotePath.of("archives/backup.zip"), new byte[4]);
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "one")
                .publish(record("one", "Backup.zip", "2026-01-01T00:00:00Z", 4));
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "two")
                .publish(record("two", "backup.zip", "2026-01-02T00:00:00Z", 4));

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertTrue(result.complete());
        assertTrue(result.entries().size() >= 1 && result.entries().size() <= 2,
                "the backing filesystem may collapse case aliases, but must expose at least one ambiguous entry");
        assertTrue(result.entries().stream().allMatch(e -> e.status() == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY));
        assertTrue(result.entries().stream().allMatch(e -> e.ownership().isEmpty()));
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.code() == RemoteBackupInventoryResult.Diagnostic.Code.CONFLICTING_OWNERSHIP
                || d.code() == RemoteBackupInventoryResult.Diagnostic.Code.AMBIGUOUS_ARCHIVE_IDENTITY));
    }

    @Test void unsafeTrailingPeriodAliasMakesTheSafeArchiveAmbiguous() throws Exception {
        var storage = new UnsafeAliasStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/Backup.zip"), new byte[4]);
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "owner")
                .publish(record("owner", "Backup.zip", "2026-01-01T00:00:00Z", 4));

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertFalse(result.complete());
        assertEquals(RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY, find(result, "Backup.zip").status());
        assertTrue(find(result, "Backup.zip").ownership().isEmpty());
    }

    @Test void malformedMetadataProducesPartialInventoryAndDoesNotMislabelArchivesUnmanaged() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/possibly-managed.zip"), new byte[4]);
        String archive = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("possibly-managed.zip".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String unsupported = "schemaVersion=99\nownerId=owner\narchive=" + archive
                + "\ncompletedAt=2026-01-01T00:00:00Z\nsizeBytes=4\nsha256=" + "ab".repeat(32) + "\n";
        storage.write(RemotePath.of("archives/.ftbbackupssmb/owner/invalid.record"), unsupported.getBytes());

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertFalse(result.complete());
        assertEquals(RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN, find(result, "possibly-managed.zip").status());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.code() == RemoteBackupInventoryResult.Diagnostic.Code.UNSUPPORTED_METADATA_VERSION));
        assertTrue(storage.exists(RemotePath.of("archives/.ftbbackupssmb/owner/invalid.record")));
    }

    @Test void listingFailureIsExplicitAndBorrowedStorageIsNotClosed() throws Exception {
        var storage = new InventoryFailingStorage(temp.resolve("remote"));
        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));
        assertFalse(result.complete());
        assertTrue(result.entries().isEmpty());
        assertEquals(RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE, result.diagnostics().get(0).code());
        assertEquals(StorageException.Kind.AUTHENTICATION_FAILED, result.diagnostics().get(0).storageFailure().orElseThrow());
        assertEquals(0, storage.closeCount);
    }

    @Test void ownerEnumerationFailureMarksOwnershipUnknown() throws Exception {
        var storage = new OwnerListingFailingStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/maybe-managed.zip"), new byte[3]);
        storage.createDirectories(RemotePath.of("archives/.ftbbackupssmb/owner"));

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertFalse(result.complete());
        assertEquals(RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN, find(result, "maybe-managed.zip").status());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.code() == RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE
                && d.storageFailure().orElseThrow() == StorageException.Kind.PERMISSION_DENIED));
    }

    @Test void archiveMetadataFailureDoesNotClaimIntegrityOrMislabelTheInventory() throws Exception {
        var storage = new ArchiveMetadataFailingStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/unknown.zip"), new byte[3]);

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertFalse(result.complete());
        assertEquals(RemoteBackupEntry.Status.ARCHIVE_METADATA_UNAVAILABLE, find(result, "unknown.zip").status());
        assertEquals(RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED, find(result, "unknown.zip").integrityStatus());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.code() == RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE));
    }

    @Test void directoryAtARecordedArchivePathIsNotReportedAsMissingOrSelectableFile() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives/backup.zip"));
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "owner")
                .publish(record("owner", "backup.zip", "2026-01-01T00:00:00Z", 3));

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertTrue(result.complete());
        assertEquals(1, result.entries().size());
        assertEquals(RemoteBackupEntry.Status.INAPPROPRIATE_TARGET, result.entries().get(0).status());
        assertTrue(result.entries().get(0).remoteMetadata().orElseThrow().directory());
    }

    @Test void archiveConfirmedMissingByFollowUpMetadataIsRepresentedAsStaleRecord() throws Exception {
        var storage = new DisappearingStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("archives"));
        storage.write(RemotePath.of("archives/gone.zip"), new byte[3]);
        new BackupOwnershipStore(storage, RemotePath.of("archives"), "owner")
                .publish(record("owner", "gone.zip", "2026-01-01T00:00:00Z", 3));
        storage.disappear = true;

        var result = new RemoteBackupInventory(storage).scan(RemotePath.of("archives"));

        assertFalse(result.complete());
        assertEquals(RemoteBackupEntry.Status.MISSING_ARCHIVE, find(result, "gone.zip").status());
    }

    @Test void emptyAndMissingDirectoriesAreCompleteAndReadOnly() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.createDirectories(RemotePath.of("empty"));
        assertTrue(new RemoteBackupInventory(storage).scan(RemotePath.of("empty")).complete());
        assertTrue(new RemoteBackupInventory(storage).scan(RemotePath.of("not-created")).entries().isEmpty());
        assertFalse(storage.exists(RemotePath.of("not-created")));
    }

    private static ManagedBackup record(String owner, String name, String completed, long size) {
        return new ManagedBackup(owner, RemotePath.of(name), Instant.parse(completed), size, "ab".repeat(32));
    }
    private static String name(RemotePath path) { return path.segments().get(path.segments().size() - 1); }
    private static RemoteBackupEntry find(RemoteBackupInventoryResult result, String name) {
        return result.entries().stream().filter(e -> name(e.path()).equals(name)).findFirst().orElseThrow();
    }
    private static final class InventoryFailingStorage extends BackupServiceTest.TestStorage {
        int closeCount;
        InventoryFailingStorage(Path path) throws IOException { super(path); createDirectories(RemotePath.of("archives")); }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            throw new StorageException(StorageException.Kind.AUTHENTICATION_FAILED, "test credentials rejected", null);
        }
        @Override public void close() { closeCount++; }
    }

    private static final class TrackingStorage extends BackupServiceTest.TestStorage {
        int mutations;
        int archiveReads;
        int metadataReads;
        int closeCount;
        TrackingStorage(Path path) throws IOException { super(path); }
        void resetActivity() { mutations = 0; archiveReads = 0; metadataReads = 0; }
        @Override public java.io.InputStream openInput(RemotePath path) throws StorageException {
            if (path.toString().contains(".record")) metadataReads++; else archiveReads++;
            return super.openInput(path);
        }
        @Override public java.io.OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
            mutations++; return super.openOutput(path, overwrite);
        }
        @Override public void createDirectories(RemotePath path) throws StorageException { mutations++; super.createDirectories(path); }
        @Override public void delete(RemotePath path) throws StorageException { mutations++; super.delete(path); }
        @Override public void move(RemotePath from, RemotePath to, boolean overwrite) throws StorageException {
            mutations++; super.move(from, to, overwrite);
        }
        @Override public void close() { closeCount++; }
    }

    private static final class OwnerListingFailingStorage extends BackupServiceTest.TestStorage {
        OwnerListingFailingStorage(Path path) throws IOException { super(path); }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            if (path.toString().equals("archives/.ftbbackupssmb/owner"))
                throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "ownership collection denied", null);
            return super.list(path);
        }
    }

    private static final class ArchiveMetadataFailingStorage extends BackupServiceTest.TestStorage {
        ArchiveMetadataFailingStorage(Path path) throws IOException { super(path); }
        @Override public java.util.Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            if (path.toString().equals("archives/unknown.zip"))
                throw new StorageException(StorageException.Kind.TIMEOUT, "archive metadata timed out", null);
            return super.metadata(path);
        }
    }

    private static final class DisappearingStorage extends BackupServiceTest.TestStorage {
        boolean disappear;
        DisappearingStorage(Path path) throws IOException { super(path); }
        @Override public java.util.Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            if (disappear && path.toString().equals("archives/gone.zip")) return java.util.Optional.empty();
            return super.metadata(path);
        }
    }

    private static final class UnsafeAliasStorage extends BackupServiceTest.TestStorage {
        UnsafeAliasStorage(Path path) throws IOException { super(path); }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            List<FileMetadata> listed = new java.util.ArrayList<>(super.list(path));
            if (path.toString().equals("archives"))
                listed.add(new FileMetadata(RemotePath.of("archives/Backup.zip."), false, 4, Instant.EPOCH));
            return listed;
        }
    }
}
