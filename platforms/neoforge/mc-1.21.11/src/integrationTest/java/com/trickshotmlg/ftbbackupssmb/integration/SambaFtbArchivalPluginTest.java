package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import dev.ftb.mods.ftbbackups.api.IArchivalPlugin;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import static org.junit.jupiter.api.Assertions.*;

class SambaFtbArchivalPluginTest {
    private static final String USER = "backup_test", PASSWORD = "test-only-password", SHARE = "backups";
    @SuppressWarnings("resource")
    private static final GenericContainer<?> SAMBA = new GenericContainer<>(DockerImageName.parse(
            "ghcr.io/dockur/samba:4.23.10@sha256:d8d025664cf6c39bc727309830b71475fdff83499e1eb75f16849cf2c5526cb3"))
            .withExposedPorts(445).withEnv("NAME", SHARE).withEnv("USER", USER).withEnv("PASS", PASSWORD);

    @TempDir Path temp;

    @BeforeAll static void startSamba() { SAMBA.start(); }
    @AfterAll static void stopSamba() { SAMBA.stop(); }

    @Test void createsLocalAndRemoteFtbZipThenRestoresItOffline() throws Exception {
        Context context = sourceContext("daily.zip");
        var plugin = plugin(PASSWORD, "worlds/server");

        long resultSize = plugin.createArchive(context);

        assertEquals(Files.size(context.archivePath()), resultSize);
        Path remote = download(RemotePath.of("daily.zip"));
        assertArrayEquals(sha256(Files.readAllBytes(context.archivePath())), sha256(Files.readAllBytes(remote)));
        List<String> restoredProgress = new ArrayList<>();
        plugin.restoreArchive(new RestoreContext(remote, temp.resolve("restored"), restoredProgress));
        assertEquals(List.of("world/level.dat", "world/region/r.0.0.mca", "config/server.properties"), context.processed);
        assertEquals(context.processed, restoredProgress);
        assertEquals("level data", Files.readString(temp.resolve("restored/world/level.dat")));
        assertEquals("motd=test", Files.readString(temp.resolve("restored/config/server.properties")));
        assertTrue(Files.isDirectory(temp.resolve("restored/world/region")));
        try (SmbStorage storage = openStorage(PASSWORD, "worlds/server")) {
            assertTrue(storage.exists(RemotePath.of("daily.zip")));
            assertTrue(storage.list(RemotePath.of("")).stream().noneMatch(entry -> entry.path().toString().endsWith(".part")));
        }
    }

    @Test void invalidCredentialsFailButPreserveTheCompletedLocalZip() throws Exception {
        Context context = sourceContext("failed.zip");
        var plugin = plugin("incorrect-password", "worlds/server");
        StorageException failure = assertThrows(StorageException.class, () -> plugin.createArchive(context));
        assertEquals(StorageException.Kind.AUTHENTICATION_FAILED, failure.kind());
        assertTrue(Files.isRegularFile(context.archivePath()));
        assertTrue(Files.size(context.archivePath()) > 0);
        try (SmbStorage storage = openStorage(PASSWORD, "worlds/server")) {
            assertFalse(storage.exists(RemotePath.of("failed.zip")));
            assertTrue(storage.list(RemotePath.of("")).stream().noneMatch(entry -> entry.path().toString().endsWith(".part")));
        }
    }

    @Test void existingRemoteBackupIsNotOverwrittenAndLocalZipIsRetained() throws Exception {
        try (SmbStorage storage = openStorage(PASSWORD, "worlds/server")) {
            storage.createDirectories(RemotePath.of(""));
            try (var output = storage.openOutput(RemotePath.of("collision.zip"))) { output.write(new byte[]{1, 2, 3}); }
        }
        Context context = sourceContext("collision.zip");
        StorageException failure = assertThrows(StorageException.class, () -> plugin(PASSWORD, "worlds/server").createArchive(context));
        assertEquals(StorageException.Kind.ALREADY_EXISTS, failure.kind());
        assertTrue(Files.isRegularFile(context.archivePath()));
        try (SmbStorage storage = openStorage(PASSWORD, "worlds/server"); var input = storage.openInput(RemotePath.of("collision.zip"))) {
            assertArrayEquals(new byte[]{1, 2, 3}, input.readAllBytes());
        }
    }

    @Test void directConfigPasswordPublishesSha256VerifiedArchiveBeforeDeletingLocalCopy() throws Exception {
        Context context = sourceContext("direct-password-delete.zip");
        SmbAddonSettings settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE,
                "worlds/server", "", USER, "", PASSWORD, 5, 20, true, false,
                VerificationPolicy.SHA256, true, true, "direct-delete", false, "", 0, 0, 0);
        var plugin = new SmbArchivalPlugin(new SmbArchivalWorkflow(() -> settings,
                name -> { fail("empty password_env must disable environment lookup"); return null; }, SmbStorage::new));

        long resultSize = plugin.createArchive(context);

        assertFalse(Files.exists(context.archivePath()));
        Path remote = download(RemotePath.of("direct-password-delete.zip"));
        assertEquals(resultSize, Files.size(remote));
        Path restored = temp.resolve("direct-password-restored");
        plugin.restoreArchive(new RestoreContext(remote, restored, new ArrayList<>()));
        assertEquals("level data", Files.readString(restored.resolve("world/level.dat")));
        assertArrayEquals(sha256(Files.readAllBytes(context.manifest().keySet().stream()
                .filter(path -> path.toString().endsWith("r.0.0.mca")).findFirst().orElseThrow())),
                sha256(Files.readAllBytes(restored.resolve("world/region/r.0.0.mca"))));
    }

    @Test void localDeletionModeRetainsArchiveWhenAuthenticationFails() throws Exception {
        Context context = sourceContext("direct-password-failure.zip");
        SmbAddonSettings settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE,
                "worlds/server", "", USER, "", "incorrect-password", 5, 20, true, false,
                VerificationPolicy.SHA256, true);
        var plugin = new SmbArchivalPlugin(new SmbArchivalWorkflow(() -> settings, name -> null, SmbStorage::new));

        assertThrows(StorageException.class, () -> plugin.createArchive(context));

        assertTrue(Files.isRegularFile(context.archivePath()));
        try (SmbStorage storage = openStorage(PASSWORD, "worlds/server")) {
            assertFalse(storage.exists(RemotePath.of("direct-password-failure.zip")));
            assertTrue(storage.list(RemotePath.of("")).stream().noneMatch(entry -> entry.path().toString().endsWith(".part")));
        }
    }

    @Test void sharedWorkflowRegistersAndPrunesManagedBackupsWithoutTouchingUnmanagedArchives() throws Exception {
        String directory = "worlds/retention-adapter";
        try (SmbStorage storage = openStorage(PASSWORD, directory);
             var output = storage.openOutput(RemotePath.of("unmanaged.zip"))) {
            output.write(new byte[]{1, 2, 3});
        }
        SmbArchivalPlugin plugin = retentionPlugin(directory);
        List<Context> contexts = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            Context context = sourceContext("managed-" + i + ".zip");
            contexts.add(context);
            assertEquals(plugin.createArchive(context), Files.size(context.archivePath()));
        }

        try (SmbStorage storage = openStorage(PASSWORD, directory)) {
            List<String> archives = storage.list(RemotePath.of("")).stream()
                    .filter(entry -> !entry.directory())
                    .map(entry -> entry.path().segments().getLast()).sorted().toList();
            assertEquals(List.of("managed-2.zip", "managed-3.zip", "unmanaged.zip"), archives);
            List<com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup> records =
                    new BackupOwnershipStore(storage, RemotePath.of(""), "adapter-retention").list();
            assertEquals(List.of("managed-2.zip", "managed-3.zip"), records.stream()
                    .map(record -> record.archive().toString()).sorted().toList());
            assertEquals(Files.size(contexts.get(1).archivePath()), records.stream()
                    .filter(record -> record.archive().toString().equals("managed-2.zip"))
                    .findFirst().orElseThrow().size());
        }

        Path remote = download(directory, RemotePath.of("managed-3.zip"));
        assertEquals(Files.size(contexts.get(2).archivePath()), Files.size(remote));
        assertArrayEquals(sha256(Files.readAllBytes(contexts.get(2).archivePath())), sha256(Files.readAllBytes(remote)));
        Path restored = temp.resolve("retained-adapter-restore");
        plugin.restoreArchive(new RestoreContext(remote, restored, new ArrayList<>()));
        assertEquals("level data", Files.readString(restored.resolve("world/level.dat")));
        assertEquals("motd=test", Files.readString(restored.resolve("config/server.properties")));
    }

    private Context sourceContext(String filename) throws Exception {
        Path root = Files.createDirectories(temp.resolve(filename).resolve("source"));
        Path region = Files.createDirectories(root.resolve("world/region"));
        Path config = Files.createDirectories(root.resolve("config"));
        Path level = Files.writeString(root.resolve("world/level.dat"), "level data");
        byte[] bytes = new byte[1_048_613]; new Random(17).nextBytes(bytes);
        Path chunk = Files.write(region.resolve("r.0.0.mca"), bytes);
        Path extra = Files.writeString(config.resolve("server.properties"), "motd=test");
        Map<Path, String> manifest = new LinkedHashMap<>();
        manifest.put(level, "world/level.dat"); manifest.put(chunk, "world/region/r.0.0.mca"); manifest.put(extra, "config/server.properties");
        return new Context(temp.resolve(filename).resolve("backups").resolve(filename), manifest, new ArrayList<>());
    }

    private SmbArchivalPlugin plugin(String password, String directory) {
        SmbAddonSettings settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, directory,
                "", USER, "INTEGRATION_TEST_PASSWORD", "", 5, 20, true, false, VerificationPolicy.SHA256, false);
        return new SmbArchivalPlugin(() -> settings, name -> password, SmbStorage::new);
    }

    private SmbArchivalPlugin retentionPlugin(String directory) {
        SmbAddonSettings settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, directory,
                "", USER, "", PASSWORD, 5, 20, true, false, VerificationPolicy.SHA256, false,
                true, "adapter-retention", 2, 0, 0);
        return new SmbArchivalPlugin(new SmbArchivalWorkflow(() -> settings, name -> {
            fail("empty password_env must disable environment lookup"); return null;
        }, SmbStorage::new));
    }

    private SmbStorage openStorage(String password, String directory) throws Exception {
        return new SmbStorage(new SmbConfiguration(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE,
                RemotePath.of(directory), USER, password, "", Duration.ofSeconds(5), Duration.ofSeconds(20), true, false));
    }

    private Path download(RemotePath path) throws Exception {
        return download("worlds/server", path);
    }

    private Path download(String directory, RemotePath path) throws Exception {
        Path file = temp.resolve("remote-copy-" + path.segments().getLast());
        try (SmbStorage storage = openStorage(PASSWORD, directory); var input = storage.openInput(path)) {
            Files.copy(input, file);
        }
        return file;
    }

    private static byte[] sha256(byte[] input) throws Exception { return MessageDigest.getInstance("SHA-256").digest(input); }

    private record Context(Path archivePath, Map<Path, String> manifest, List<String> processed)
            implements IArchivalPlugin.ArchivalContext {
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("samba-ftb-test"); }
        @Override public void notifyProcessingFile(String filename) { processed.add(filename); }
        @Override public int compressionLevel() { return 5; }
    }

    private record RestoreContext(Path archivePath, Path destinationFolder, List<String> processed)
            implements IArchivalPlugin.RestorationContext {
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("samba-ftb-test"); }
        @Override public void notifyProcessingFile(String filename) { processed.add(filename); }
    }
}
