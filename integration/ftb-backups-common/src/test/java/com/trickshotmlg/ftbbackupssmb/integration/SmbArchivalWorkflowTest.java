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

    private static SmbArchivalWorkflow workflow(Supplier<SmbAddonSettings> settings,
                                                Function<String, String> environment,
                                                SmbArchivalWorkflow.StorageFactory factory) {
        return new SmbArchivalWorkflow(settings, environment, factory);
    }

    private static SmbAddonSettings settings() {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD",
                5, 15, false, false, VerificationPolicy.SHA256);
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
            try { Files.move(resolve(source), resolve(target), overwrite ? new StandardCopyOption[]{StandardCopyOption.REPLACE_EXISTING} : new StandardCopyOption[]{}); }
            catch (IOException e) { throw new StorageException("move failed", e); }
        }
        @Override public void close() { closeCalls++; }
    }
}
