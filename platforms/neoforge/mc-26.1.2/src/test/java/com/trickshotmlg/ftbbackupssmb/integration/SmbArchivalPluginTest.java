package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import dev.ftb.mods.ftbbackups.api.IArchivalPlugin;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.*;

class SmbArchivalPluginTest {
    @TempDir Path temp;

    @Test
    void exposesStableIdentifierAndZipExtensionUsingPublishedApi() {
        SmbArchivalPlugin plugin = new SmbArchivalPlugin();

        assertEquals(Identifier.fromNamespaceAndPath("ftbbackupssmb", "smb"), plugin.getId());
        assertEquals("zip", plugin.getFileExtension());
    }

    @Test
    void adaptsPublishedManifestAndProgressAndRestoresWithoutSmbConfiguration() throws Exception {
        Path source = Files.writeString(temp.resolve("level.dat"), "level data");
        Path archive = temp.resolve("backups/world.zip");
        List<String> createdProgress = new ArrayList<>();
        Map<Path, String> manifest = new LinkedHashMap<>();
        manifest.put(source, "world/level.dat");
        SmbAddonSettings missingCredentials = new SmbAddonSettings("", 445, "", "", "", "", "", "",
                10, 60, true, false, com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy.SHA256, false);
        SmbArchivalPlugin plugin = new SmbArchivalPlugin(new SmbArchivalWorkflow(
                () -> missingCredentials,
                key -> null, config -> { throw new AssertionError("SMB must not connect"); }));

        assertThrows(IllegalStateException.class, () -> plugin.createArchive(
                new CreateContext(archive, manifest, 4, createdProgress)));
        assertTrue(Files.isRegularFile(archive));
        assertEquals(List.of("world/level.dat"), createdProgress);
        assertEquals(1, ZipArchives.validate(archive, com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults()).files());

        List<String> restoredProgress = new ArrayList<>();
        Path restored = temp.resolve("restored");
        plugin.restoreArchive(new RestoreContext(archive, restored, restoredProgress));
        assertEquals("level data", Files.readString(restored.resolve("world/level.dat")));
        assertEquals(List.of("world/level.dat"), restoredProgress);
    }

    private record CreateContext(Path archivePath, Map<Path, String> manifest, int compressionLevel,
                                 List<String> progress) implements IArchivalPlugin.ArchivalContext {
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("ftbbackups-adapter-test"); }
        @Override public void notifyProcessingFile(String filename) { progress.add(filename); }
    }

    private record RestoreContext(Path archivePath, Path destinationFolder,
                                  List<String> progress) implements IArchivalPlugin.RestorationContext {
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("ftbbackups-adapter-test"); }
        @Override public void notifyProcessingFile(String filename) { progress.add(filename); }
    }
}
