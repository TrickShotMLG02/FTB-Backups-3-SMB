package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FtbManifestAdapterTest {
    @Test void adaptsExplicitNestedAndExtraFilesWithBothSeparatorStyles() {
        Map<Path, String> manifest = new LinkedHashMap<>();
        String windowsName = String.join(Character.toString((char) 92), "saves", "World", "level.dat");
        manifest.put(Path.of("world", "level.dat"), windowsName);
        manifest.put(Path.of("config", "mod.toml"), "config/mod.toml");
        ArchiveManifest adapted = FtbManifestAdapter.adapt(manifest);
        assertEquals(2, adapted.fileCount());
        assertEquals("saves/World/level.dat", adapted.entries().getFirst().name());
        assertEquals("config/mod.toml", adapted.entries().get(1).name());
    }

    @Test void supportsEmptyManifestsAndUnicodeNames() {
        assertTrue(FtbManifestAdapter.adapt(Map.of()).entries().isEmpty());
        var adapted = FtbManifestAdapter.adapt(Map.of(Path.of("save"), "saves/世界/level.dat"));
        assertEquals("saves/世界/level.dat", adapted.entries().getFirst().name());
    }

    @Test void rejectsUnsafeDuplicateAndConflictingArchivePaths() {
        assertThrows(IllegalArgumentException.class, () -> FtbManifestAdapter.adapt(Map.of(Path.of("one"), "../escape")));
        Map<Path, String> duplicate = new LinkedHashMap<>();
        duplicate.put(Path.of("one"), "save/file.dat");
        duplicate.put(Path.of("two"), "save\\file.dat");
        assertThrows(IllegalArgumentException.class, () -> FtbManifestAdapter.adapt(duplicate));
    }
}
