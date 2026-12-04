package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FtbManifestAdapterTest {
    @TempDir Path temp;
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

    @Test void rejectsExplicitCredentialConfigAndConfigDirectoryEntries() throws Exception {
        Path configDirectory = Files.createDirectories(temp.resolve("config"));
        Path credentialConfig = Files.writeString(configDirectory.resolve("ftbbackupssmb.toml"), "password = 'secret'");
        assertThrows(IllegalArgumentException.class,
                () -> FtbManifestAdapter.adapt(Map.of(credentialConfig, "config/ftbbackupssmb.toml"), credentialConfig));
        assertThrows(IllegalArgumentException.class,
                () -> FtbManifestAdapter.adapt(Map.of(configDirectory, "config/"), credentialConfig));
        assertThrows(IllegalArgumentException.class,
                () -> FtbManifestAdapter.adapt(Map.of(credentialConfig.getParent().resolve(".").resolve(credentialConfig.getFileName()), "extra/config.toml"), credentialConfig));
    }

    @Test void rejectsExistingSymlinkAliasesToCredentialConfig() throws Exception {
        Path credentialConfig = Files.writeString(temp.resolve("ftbbackupssmb.toml"), "password = 'secret'");
        Path alias = temp.resolve("config-alias.toml");
        try {
            Files.createSymbolicLink(alias, credentialConfig.getFileName());
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException unavailable) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symbolic links are unavailable for this test user");
        }
        assertThrows(IllegalArgumentException.class,
                () -> FtbManifestAdapter.adapt(Map.of(alias, "alias.toml"), credentialConfig));
    }
}
