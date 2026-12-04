package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SmbArchivalWorkflowTest {
    @TempDir Path temp;

    @Test
    void createsLocalZipAndVerifiedRemoteCopyWithOneFileProgressNotification() throws Exception {
        Path source = Files.createDirectories(temp.resolve("source/world"));
        Path level = Files.writeString(source.resolve("level.dat"), "level data");
        Path extra = Files.writeString(temp.resolve("server.properties"), "motd=test");
        Path archive = temp.resolve("backups/nightly.zip");
        MapBuilder manifest = new MapBuilder().add(level, "world/level.dat").add(extra, "server.properties");
        LocalStorage storage = new LocalStorage(temp.resolve("remote"));
        List<String> progress = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings(), key -> "test-password", config -> storage);

        long result = workflow.createArchive(archive, manifest.values(), 5, progress::add, null);

        assertEquals(Files.size(archive), result);
        assertEquals(List.of("world/level.dat", "server.properties"), progress);
        assertArrayEquals(Files.readAllBytes(archive), Files.readAllBytes(storage.file("nightly.zip")));
        assertEquals(1, storage.closeCalls);
        assertFalse(storage.files().stream().anyMatch(name -> name.endsWith(".part")));
    }

    @Test
    void retentionWorkflowRegistersAndPrunesAfterSuccessfulRemotePublication() throws Exception {
        LocalStorage storage = new LocalStorage(temp.resolve("retention-remote"));
        SmbArchivalWorkflow workflow = workflow(() -> retentionSettings(), key -> "test-password", config -> storage);
        Path firstSource = Files.writeString(temp.resolve("retention-first.txt"), "first");
        Path secondSource = Files.writeString(temp.resolve("retention-second.txt"), "second");
        Path thirdSource = Files.writeString(temp.resolve("retention-third.txt"), "third");
        Path first = temp.resolve("backups/a.zip"), second = temp.resolve("backups/b.zip"), third = temp.resolve("backups/c.zip");
        workflow.createArchive(first, new MapBuilder().add(firstSource, "data.txt").values(), 5, null, null);
        workflow.createArchive(second, new MapBuilder().add(secondSource, "data.txt").values(), 5, null, null);
        long thirdSize = workflow.createArchive(third, new MapBuilder().add(thirdSource, "data.txt").values(), 5, null, null);

        assertFalse(storage.exists(RemotePath.of("a.zip")));
        assertTrue(storage.exists(RemotePath.of("b.zip")));
        assertTrue(storage.exists(RemotePath.of("c.zip")));
        var records = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test");
        assertTrue(records.read(RemotePath.of("a.zip")).isEmpty());
        assertEquals(2, records.list().size());
        assertEquals(Files.size(storage.file("c.zip")), thirdSize);
        assertEquals(6, storage.closeCalls);
    }

    @Test
    void preservesLocalArchiveAndCleansTemporaryRemoteFileWhenPublicationFails() throws Exception {
        Path source = Files.writeString(temp.resolve("source.txt"), "retain the local archive");
        Path archive = temp.resolve("backups/failed.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote"));
        storage.failMove = true;
        SmbArchivalWorkflow workflow = workflow(() -> settings(), key -> "test-password", config -> storage);

        StorageException failure = assertThrows(StorageException.class,
                () -> workflow.createArchive(archive, new MapBuilder().add(source, "source.txt").values(), 5, null, null));

        assertEquals(StorageException.Kind.CONNECTION_FAILED, failure.kind());
        assertTrue(Files.isRegularFile(archive));
        assertEquals(1, storage.closeCalls);
        assertFalse(storage.files().stream().anyMatch(name -> name.endsWith(".part")));
    }

    @Test
    void restorationDoesNotResolveConfigurationOrOpenStorage() throws Exception {
        Path source = Files.writeString(temp.resolve("source.txt"), "offline restore");
        Path archive = temp.resolve("offline.zip");
        SmbArchivalWorkflow creator = workflow(() -> settings(), key -> "unused",
                config -> openLocalStorage(temp.resolve("other")));
        creator.createArchive(archive, new MapBuilder().add(source, "world/source.txt").values(), 4, null, null);
        List<String> progress = new ArrayList<>();
        SmbArchivalWorkflow offline = workflow(() -> { throw new AssertionError("settings should be lazy"); },
                key -> { throw new AssertionError("environment should not be read"); },
                config -> { throw new AssertionError("restore should not connect"); });

        offline.restoreArchive(archive, temp.resolve("restored"), progress::add);

        assertEquals("offline restore", Files.readString(temp.resolve("restored/world/source.txt")));
        assertEquals(List.of("world/source.txt"), progress);
    }

    @Test
    void rejectsExistingLocalArchiveBeforeOpeningRemoteStorage() throws Exception {
        Path source = Files.writeString(temp.resolve("source.txt"), "new");
        Path archive = Files.writeString(temp.resolve("backup.zip"), "existing");
        SmbArchivalWorkflow workflow = workflow(() -> settings(), key -> "unused", config -> {
            throw new AssertionError("storage should not open on local collision");
        });
        assertThrows(IOException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, null));
        assertEquals("existing", Files.readString(archive));
    }

    @Test
    void deletesOnlyTheCreatedLocalArchiveAfterRemoteSha256Publication() throws Exception {
        Path source = Files.writeString(temp.resolve("source-delete.txt"), "remote verified");
        Path archive = temp.resolve("backups/delete.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-delete"));
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> storage);

        long result = workflow.createArchive(archive, new MapBuilder().add(source, "source.txt").values(), 5, null, null);

        assertFalse(Files.exists(archive));
        assertEquals(1, storage.closeCalls);
        assertTrue(storage.exists(RemotePath.of("delete.zip")));
        assertEquals(Files.size(storage.file("delete.zip")), result);
    }

    @Test
    void preservesLocalArchiveWhenRetentionCannotVerifyTheCurrentRemoteCopy() throws Exception {
        Path source = Files.writeString(temp.resolve("source-current-check.txt"), "current archive integrity");
        Path archive = temp.resolve("backups/current-check.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-current-check"));
        boolean[] replaced = {false};
        storage.afterMove = () -> {
            try {
                if (replaced[0]) return;
                replaced[0] = true;
                Path remoteArchive = storage.file("current-check.zip");
                byte[] contents = Files.readAllBytes(remoteArchive);
                contents[contents.length / 2] ^= 1;
                Files.write(remoteArchive, contents);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        };
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, true, true, "workflow-test", 2, 0, 0),
                key -> "password", config -> storage);

        long result = workflow.createArchive(archive, new MapBuilder().add(source, "source.txt").values(), 5, null, logs::add);

        assertTrue(result > 0);
        assertTrue(Files.isRegularFile(archive), "local copy must remain when current remote integrity is uncertain");
        assertTrue(storage.exists(RemotePath.of("current-check.zip")));
        assertTrue(logs.stream().anyMatch(message -> message.contains("newly published remote archive could not be verified")));
    }

    @Test
    void failedPublicationRetainsLocalArchiveWhenDeletionIsEnabled() throws Exception {
        Path source = Files.writeString(temp.resolve("source-fail-delete.txt"), "retain");
        Path archive = temp.resolve("backups/failed-delete.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-fail-delete"));
        storage.failMove = true;
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> storage);

        assertThrows(IOException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, null));

        assertTrue(Files.isRegularFile(archive));
        assertFalse(storage.files().stream().anyMatch(name -> name.endsWith(".part")));
    }

    @Test
    void rejectsNonSha256DeletionBeforeCreatingTheLocalArchive() {
        Path archive = temp.resolve("backups/no-delete.zip");
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SIZE), key -> "password",
                config -> { throw new AssertionError("storage should not open"); });
        assertThrows(IllegalStateException.class, () -> workflow.createArchive(archive, java.util.Map.of(), 5, null, null));
        assertFalse(Files.exists(archive));
    }

    @Test
    void changedLocalPathIsPreservedAfterRemotePublicationAndCleanupWarningIsObservable() throws Exception {
        Path source = Files.writeString(temp.resolve("source-replace.txt"), "uploaded data");
        Path archive = temp.resolve("backups/replaced.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-replaced"));
        storage.afterMove = () -> {
            try {
                Files.delete(archive);
                Files.writeString(archive, "replacement created during upload");
            } catch (IOException e) { throw new RuntimeException(e); }
        };
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> storage);

        assertTrue(workflow.createArchive(archive, new MapBuilder().add(source, "source.txt").values(), 5,
                null, logs::add) > 0);

        assertEquals("replacement created during upload", Files.readString(archive));
        assertTrue(logs.stream().anyMatch(message -> message.contains("path changed")));
        assertTrue(storage.exists(RemotePath.of("replaced.zip")));
    }

    @Test
    void replacementBeforeUploadIsNotDeletedByLocalCleanup() throws Exception {
        Path source = Files.writeString(temp.resolve("source-before-upload.txt"), "created archive contents");
        Path archive = temp.resolve("backups/replaced-before-upload.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-replaced-before-upload"));
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> {
            try {
                Files.writeString(archive, "external replacement before upload");
            } catch (IOException e) {
                throw new StorageException("Could not replace the test archive", e);
            }
            return storage;
        });

        assertThrows(IOException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, logs::add));

        assertEquals("external replacement before upload", Files.readString(archive));
        assertFalse(storage.exists(RemotePath.of("replaced-before-upload.zip")));
        assertTrue(logs.stream().anyMatch(message -> message.contains("replication failed")));
    }

    @Test
    void closesStorageBeforeDeletingLocalArchiveAndRetainsItWhenCloseFails() throws Exception {
        Path source = Files.writeString(temp.resolve("source-close.txt"), "close failure");
        Path archive = temp.resolve("backups/close-failure.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-close"));
        storage.failClose = true;
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> storage);

        assertThrows(IOException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, null));

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("close-failure.zip")));
        assertEquals(1, storage.closeCalls);
    }

    @Test
    void preservesLocalArchiveWhenRemoteRenameOutcomeIsUncertain() throws Exception {
        Path source = Files.writeString(temp.resolve("source-uncertain.txt"), "ambiguous");
        Path archive = temp.resolve("backups/uncertain.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-uncertain"));
        storage.failAfterMove = true;
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SHA256), key -> "password", config -> storage);

        assertThrows(StorageException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, null));

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("uncertain.zip")));
    }

    @Test
    void refusesToArchiveTheCredentialBearingConfigBeforeCreatingZip() throws Exception {
        Path configDirectory = Files.createDirectories(temp.resolve("config"));
        Path secretConfig = Files.writeString(configDirectory.resolve("ftbbackupssmb.toml"), "password = 'secret'");
        Path archive = temp.resolve("backups/config.zip");
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings(), key -> "password",
                config -> { throw new AssertionError("storage should not open"); }, () -> secretConfig);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> workflow.createArchive(
                archive, new MapBuilder().add(secretConfig, "config/ftbbackupssmb.toml").values(), 5, null, null));

        assertTrue(failure.getMessage().contains("remove it from extra_files"));
        assertFalse(Files.exists(archive));
    }

    private static SmbArchivalWorkflow workflow(Supplier<SmbAddonSettings> settings,
                                                Function<String, String> environment,
                                                SmbArchivalWorkflow.StorageFactory factory) {
        return new SmbArchivalWorkflow(settings, environment, factory);
    }

    private static SmbAddonSettings settings() {
        return settings(false, VerificationPolicy.SHA256);
    }

    private static SmbAddonSettings settings(boolean deleteLocal, VerificationPolicy verification) {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, verification, deleteLocal);
    }

    private static SmbAddonSettings retentionSettings() {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, false, true, "workflow-test", 2, 0, 0);
    }

    private static LocalStorage openLocalStorage(Path root) throws StorageException {
        try { return new LocalStorage(root); }
        catch (IOException e) { throw new StorageException("test storage setup failed", e); }
    }

    private static final class MapBuilder {
        private final java.util.LinkedHashMap<Path, String> values = new java.util.LinkedHashMap<>();
        MapBuilder add(Path path, String name) { values.put(path, name); return this; }
        java.util.Map<Path, String> values() { return values; }
    }

    private static final class LocalStorage implements Storage {
        private final Path root;
        private int closeCalls;
        private boolean failMove;
        private boolean failAfterMove;
        private boolean failClose;
        private Runnable afterMove;
        private LocalStorage(Path root) throws IOException { this.root = Files.createDirectories(root); }
        private Path file(String name) { return root.resolve(name); }
        private Path resolve(RemotePath path) { Path result = root; for (String segment : path.segments()) result = result.resolve(segment); return result; }
        private List<String> files() throws IOException {
            try (var paths = Files.walk(root)) {
                return paths.filter(Files::isRegularFile).map(root::relativize).map(Path::toString).toList();
            }
        }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            try { return Files.newInputStream(resolve(path)); }
            catch (IOException e) { throw new StorageException(StorageException.Kind.NOT_FOUND, "missing file", e); }
        }
        @Override public OutputStream openOutput(RemotePath path) throws StorageException { return openOutput(path, false); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
            Path file = resolve(path);
            try {
                Files.createDirectories(file.getParent());
                return Files.newOutputStream(file, overwrite
                        ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING}
                        : new StandardOpenOption[]{StandardOpenOption.CREATE_NEW});
            } catch (IOException e) { throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "open failed", e); }
        }
        @Override public boolean exists(RemotePath path) throws StorageException { return Files.exists(resolve(path)); }
        @Override public Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            Path file = resolve(path);
            if (!Files.exists(file)) return Optional.empty();
            try {
                boolean directory = Files.isDirectory(file);
                return Optional.of(new FileMetadata(path, directory, directory ? -1 : Files.size(file), Instant.EPOCH));
            } catch (IOException e) { throw new StorageException("metadata failed", e); }
        }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            try (var children = Files.list(resolve(path))) {
                return children.map(child -> new FileMetadata(path.resolve(child.getFileName().toString()),
                        Files.isDirectory(child), size(child), Instant.EPOCH)).toList();
            } catch (IOException e) { throw new StorageException("list failed", e); }
        }
        private long size(Path path) { try { return Files.isDirectory(path) ? -1 : Files.size(path); } catch (IOException e) { return -1; } }
        @Override public void createDirectories(RemotePath path) throws StorageException {
            try { Files.createDirectories(resolve(path)); } catch (IOException e) { throw new StorageException("mkdir failed", e); }
        }
        @Override public void delete(RemotePath path) throws StorageException {
            try { Files.deleteIfExists(resolve(path)); } catch (IOException e) { throw new StorageException("delete failed", e); }
        }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            if (failMove) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "move failed", null);
            try {
                Files.move(resolve(source), resolve(target), overwrite ? new StandardCopyOption[]{StandardCopyOption.REPLACE_EXISTING} : new StandardCopyOption[]{});
                if (failAfterMove) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "connection lost after move", null);
                if (afterMove != null) afterMove.run();
            } catch (StorageException e) { throw e; }
            catch (IOException e) { throw new StorageException("move failed", e); }
        }
        @Override public void close() throws StorageException {
            closeCalls++;
            if (failClose) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "close failed", null);
        }
    }
}
