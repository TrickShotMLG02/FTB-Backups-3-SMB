package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class BackupOwnershipStoreTest {
    @TempDir Path temp;
    private ManagedBackup record(String owner, String name) { return new ManagedBackup(owner, RemotePath.of(name), Instant.parse("2026-12-04T03:00:00Z"), 17, "ab".repeat(32)); }
    @Test void publishesReadsListsAndRemovesMetadataOnly() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        storage.write(RemotePath.of("archives/backup.zip"), new byte[17]);
        var store = new BackupOwnershipStore(storage, RemotePath.of("archives"), "Survival");
        ManagedBackup item = record("survival", "backup.zip"); store.publish(item);
        assertEquals(item, store.read(RemotePath.of("backup.zip")).orElseThrow());
        assertEquals(List.of(item), store.list());
        assertThrows(Exception.class, () -> store.publish(item));
        store.remove(RemotePath.of("backup.zip"));
        assertTrue(storage.exists(RemotePath.of("archives/backup.zip")));
        assertTrue(store.list().isEmpty());
    }
    @Test void ownersHaveSeparateInventoriesAndRejectOwnerMismatch() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        var first = new BackupOwnershipStore(storage, RemotePath.of("archives"), "one");
        var second = new BackupOwnershipStore(storage, RemotePath.of("archives"), "two");
        assertThrows(java.io.IOException.class, () -> first.publish(record("two", "x.zip")));
        first.publish(record("one", "x.zip"));
        assertTrue(second.list().isEmpty());
    }
    @Test void namesAreCanonicalAndInvalidArchiveReferencesAreRejected() {
        assertEquals("backup", new RetentionPolicy("Backup", 1, 0, 0).ownerId());
        assertThrows(IllegalArgumentException.class, () -> record("owner", "../outside.zip"));
        assertThrows(IllegalArgumentException.class, () -> record("owner", "unsafe.zip.part"));
    }
}
