package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class RetentionPlannerTest {
    private static ManagedBackup backup(String name, String day, long size) {
        return new ManagedBackup("server-1", RemotePath.of(name), Instant.parse(day + "T00:00:00Z"), size, "a".repeat(64));
    }
    @Test void countLimitPreservesCurrentAndNewest() {
        var backups = List.of(backup("a.zip", "2025-01-01", 1), backup("b.zip", "2025-01-02", 1), backup("c.zip", "2025-01-03", 1));
        assertEquals(List.of("a.zip"), RetentionPlanner.plan(backups, new RetentionPolicy("server-1", 2, 0, 0), "c.zip", Instant.parse("2025-01-04T00:00:00Z")).stream().map(b -> b.archive().toString()).toList());
    }
    @Test void ageBoundaryIsStrictAndOwnersAreIsolated() {
        var old = backup("old.zip", "2025-01-01", 1);
        assertEquals(List.of(), RetentionPlanner.plan(List.of(old), new RetentionPolicy("server-1", 0, 1, 0), "old.zip", Instant.parse("2025-01-02T00:00:00Z")));
        assertEquals(List.of(), RetentionPlanner.plan(List.of(old), new RetentionPolicy("other", 0, 1, 0), "", Instant.parse("2025-01-03T00:00:00Z")));
    }
    @Test void rejectsUnsafeOwnerAndOverflow() {
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy("../bad", 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new RetentionPolicy("server", 0, 0, Long.MAX_VALUE).maxTotalBytes());
    }
}
