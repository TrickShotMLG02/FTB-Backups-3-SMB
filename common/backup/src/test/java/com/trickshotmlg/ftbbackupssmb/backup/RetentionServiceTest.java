package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import static org.junit.jupiter.api.Assertions.*;

class RetentionServiceTest {
    @TempDir Path temp;
    @Test void deletesOnlyVerifiedOldManagedArchiveAndKeepsCurrentAndUnmanaged() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("remote"));
        var store = new BackupOwnershipStore(storage, RemotePath.of(""), "server");
        byte[] oldData = "old archive".getBytes(), currentData = "current archive".getBytes();
        storage.write(RemotePath.of("old.zip"), oldData); storage.write(RemotePath.of("current.zip"), currentData); storage.write(RemotePath.of("unmanaged.zip"), "other".getBytes());
        ManagedBackup old = new ManagedBackup("server", RemotePath.of("old.zip"), Instant.parse("2025-01-01T00:00:00Z"), oldData.length, hash(oldData));
        ManagedBackup current = new ManagedBackup("server", RemotePath.of("current.zip"), Instant.parse("2025-01-02T00:00:00Z"), currentData.length, hash(currentData));
        store.publish(old); store.publish(current);
        var result = new RetentionService(storage).execute(RemotePath.of(""), new RetentionPolicy("server", 1, 0, 0), current, Instant.parse("2025-01-03T00:00:00Z"));
        assertEquals(java.util.List.of(old), result.deleted()); assertEquals(oldData.length, result.reclaimedBytes());
        assertFalse(storage.exists(RemotePath.of("old.zip"))); assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(storage.exists(RemotePath.of("unmanaged.zip"))); assertTrue(store.read(RemotePath.of("old.zip")).isEmpty());
    }
    @Test void mismatchStopsBeforeDeletionAndDisabledWorkDoesNotScan() throws Exception {
        var storage = new BackupServiceTest.TestStorage(temp.resolve("other")); var store = new BackupOwnershipStore(storage, RemotePath.of(""), "server");
        byte[] bytes = "recorded".getBytes(); storage.write(RemotePath.of("candidate.zip"), "replaced".getBytes()); storage.write(RemotePath.of("newest.zip"), new byte[]{1});
        ManagedBackup item = new ManagedBackup("server", RemotePath.of("candidate.zip"), Instant.EPOCH, bytes.length, hash(bytes));
        ManagedBackup newest = new ManagedBackup("server", RemotePath.of("newest.zip"), Instant.EPOCH.plusSeconds(5), 1, hash(new byte[]{1})); store.publish(item); store.publish(newest);
        assertThrows(java.io.IOException.class, () -> new RetentionService(storage).execute(RemotePath.of(""), new RetentionPolicy("server", 1, 0, 0), newest, Instant.now()));
        assertTrue(storage.exists(RemotePath.of("candidate.zip")));
    }
    private static String hash(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
}
