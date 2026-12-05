package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class InventoryPageTest {
    @Test void paginatesTenEntriesAndFormatsManagedAndUnmanagedStatusesLiterally() {
        List<RemoteBackupEntry> entries = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            RemotePath path = RemotePath.of("backup-" + i + ".zip");
            entries.add(new RemoteBackupEntry(path,
                    Optional.of(new FileMetadata(path, false, 100 + i, Instant.EPOCH)), Optional.empty(),
                    i == 0 ? RemoteBackupEntry.Status.UNMANAGED : RemoteBackupEntry.Status.MANAGED_SIZE_MATCH,
                    RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
        }
        RemoteBackupInventoryResult inventory = new RemoteBackupInventoryResult(entries, List.of(), true);

        InventoryPage first = InventoryPage.of(inventory, 1);
        InventoryPage second = InventoryPage.of(inventory, 2);

        assertEquals(2, first.pageCount());
        assertEquals(10, first.lines().size());
        assertEquals(1, second.lines().size());
        assertTrue(first.lines().getFirst().contains("unmanaged"));
        assertTrue(first.lines().get(1).contains("not SHA-256 verified"));
    }

    @Test void handlesEmptyAndHugePageRequestsWithoutOverflow() {
        RemoteBackupInventoryResult empty = new RemoteBackupInventoryResult(List.of(), List.of(), true);
        assertEquals(1, InventoryPage.of(empty, 1).pageCount());
        assertTrue(InventoryPage.of(empty, 1).lines().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> InventoryPage.of(empty, Integer.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> InventoryPage.of(empty, 0));
    }

    @Test void incompleteInventoryBoundsAndSanitizesDiagnostics() {
        var diagnostic = new RemoteBackupInventoryResult.Diagnostic(
                RemoteBackupInventoryResult.Diagnostic.Code.INVALID_METADATA, Optional.empty(), "unsafe\nmessage", Optional.empty());
        InventoryPage page = InventoryPage.of(new RemoteBackupInventoryResult(List.of(), List.of(diagnostic), false), 1);
        assertFalse(page.complete());
        assertEquals(List.of("unsafe?message"), page.diagnostics());
    }
}
