package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.storage.FileMetadata;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import com.trickshotmlg.ftbbackupssmb.storage.Storage;
import com.trickshotmlg.ftbbackupssmb.storage.StorageException;
import dev.ftb.mods.ftbbackups.api.IArchivalPlugin;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import static org.junit.jupiter.api.Assertions.*;

class SmbArchivalPluginTest {
    @TempDir Path temp;

    @Test void registersStableZipIdentity() throws Exception {
        var plugin = plugin(new TestStorage(temp.resolve("remote")), () -> settings());
        assertEquals("ftbbackupssmb:smb", plugin.getId().toString());
        assertEquals("zip", plugin.getFileExtension());
        assertEquals("save.zip", plugin.addFileExtension("save"));
    }

    @Test void createsOneLocalZipAndVerifiedRemoteCopyWithOneProgressEventPerFile() throws Exception {
        Path world = Files.createDirectories(temp.resolve("world"));
        Path level = Files.writeString(world.resolve("level.dat"), "level");
        Path region = Files.createDirectories(world.resolve("region"));
        Path chunk = Files.write(region.resolve("r.0.0.mca"), new byte[]{0, 1, -1, 42});
        Path extra = Files.writeString(temp.resolve("server.properties"), "motd=test");
        Path archive = temp.resolve("backups/daily.zip");
        Map<Path, String> files = new LinkedHashMap<>();
        files.put(level, "world/level.dat");
        files.put(chunk, "world/region/r.0.0.mca");
        files.put(extra, "server.properties");
        Context context = new Context(archive, files, 7);
        TestStorage storage = new TestStorage(temp.resolve("remote"));
        SmbArchivalPlugin plugin = plugin(storage, SmbArchivalPluginTest::settings);

        long size = plugin.createArchive(context);

        assertEquals(Files.size(archive), size);
        assertEquals(List.of("world/level.dat", "world/region/r.0.0.mca", "server.properties"), context.processed);
        Path remote = storage.resolve(RemotePath.of("daily.zip"));
        assertTrue(Files.exists(remote));
        assertArrayEquals(Files.readAllBytes(archive), Files.readAllBytes(remote));
        assertEquals(3, ZipArchives.validate(archive, ExtractionLimits.defaults()).files());
        assertTrue(storage.files().stream().noneMatch(name -> name.endsWith(".part")));
        assertEquals(1, storage.closeCalls);
    }

    @Test void emptyManifestCreatesValidArchivesWithoutProgressCallbacks() throws Exception {
        TestStorage storage = new TestStorage(temp.resolve("remote"));
        Context context = new Context(temp.resolve("empty/empty.zip"), Map.of(), 0);
        long size = plugin(storage, SmbArchivalPluginTest::settings).createArchive(context);
        assertTrue(size > 0);
        assertTrue(context.processed.isEmpty());
        assertEquals(0, ZipArchives.validate(context.archivePath(), ExtractionLimits.defaults()).files());
    }

    @Test void localArchiveIsKeptWhenRemoteAuthenticationOrPublicationFails() throws Exception {
        Path file = Files.writeString(temp.resolve("input.txt"), "keep local copy");
        Context context = new Context(temp.resolve("backups/retained.zip"), Map.of(file, "input.txt"), 5);
        SmbArchivalPlugin noConnection = new SmbArchivalPlugin(SmbArchivalPluginTest::settings, key -> "secret",
                configuration -> { throw new StorageException(StorageException.Kind.AUTHENTICATION_FAILED, "rejected", null); });
        assertThrows(StorageException.class, () -> noConnection.createArchive(context));
        assertTrue(Files.isRegularFile(context.archivePath()));
        assertEquals(1, ZipArchives.validate(context.archivePath(), ExtractionLimits.defaults()).files());

        TestStorage failedMove = new TestStorage(temp.resolve("remote2"));
        failedMove.failMove = true;
        Context second = new Context(temp.resolve("backups/retained-2.zip"), Map.of(file, "input.txt"), 5);
        assertThrows(StorageException.class, () -> plugin(failedMove, SmbArchivalPluginTest::settings).createArchive(second));
        assertTrue(Files.isRegularFile(second.archivePath()));
        assertEquals(1, failedMove.closeCalls);
        assertTrue(failedMove.files().stream().noneMatch(name -> name.endsWith(".part")));
    }

    @Test void doesNotOverwriteExistingLocalOrRemoteBackups() throws Exception {
        Path file = Files.writeString(temp.resolve("input.txt"), "new");
        TestStorage storage = new TestStorage(temp.resolve("remote"));
        storage.write(RemotePath.of("existing.zip"), new byte[]{9, 8, 7});
        Context remoteCollision = new Context(temp.resolve("backups/existing.zip"), Map.of(file, "input.txt"), 5);
        assertThrows(StorageException.class, () -> plugin(storage, SmbArchivalPluginTest::settings).createArchive(remoteCollision));
        assertArrayEquals(new byte[]{9, 8, 7}, Files.readAllBytes(storage.resolve(RemotePath.of("existing.zip"))));
        assertTrue(Files.isRegularFile(remoteCollision.archivePath()));

        Context localCollision = new Context(temp.resolve("backups/existing.zip"), Map.of(file, "input.txt"), 5);
        assertThrows(IOException.class, () -> plugin(storage, SmbArchivalPluginTest::settings).createArchive(localCollision));
    }

    @Test void restoresValidLocalArchiveWithoutResolvingAnySmbSettings() throws Exception {
        Path source = Files.createDirectories(temp.resolve("source/world"));
        Files.writeString(source.resolve("level.dat"), "offline world");
        Path archive = temp.resolve("offline.zip");
        ZipArchives.create(ArchiveManifest.of(List.of(com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry.file(
                source.resolve("level.dat"), "world/level.dat"))), archive, 5, null);
        List<String> progress = new ArrayList<>();
        SmbArchivalPlugin plugin = new SmbArchivalPlugin(() -> { throw new AssertionError("SMB settings accessed on restore"); },
                key -> { throw new AssertionError("environment accessed on restore"); }, configuration -> {
                    throw new AssertionError("SMB connection opened on restore");
                });

        plugin.restoreArchive(new RestoreContext(archive, temp.resolve("restored"), progress));

        assertEquals("offline world", Files.readString(temp.resolve("restored/world/level.dat")));
        assertEquals(List.of("world/level.dat"), progress);
    }

    @Test void restorationRejectsUnsafeArchivesBeforeWritingOutsideDestination() throws Exception {
        Path archive = temp.resolve("unsafe.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("../escape.txt"));
            zip.write("bad".getBytes());
            zip.closeEntry();
        }
        SmbArchivalPlugin plugin = plugin(new TestStorage(temp.resolve("unused")), SmbArchivalPluginTest::settings);
        Path destination = temp.resolve("restore-target");
        assertThrows(IOException.class, () -> plugin.restoreArchive(new RestoreContext(archive, destination, new ArrayList<>())));
        assertFalse(Files.exists(temp.resolve("escape.txt")));
        assertFalse(Files.exists(destination.resolve("escape.txt")));
    }

    private static SmbAddonSettings settings() {
        return new SmbAddonSettings("samba", 445, "share", "mc-backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, false);
    }

    private SmbArchivalPlugin plugin(TestStorage storage, Supplier<SmbAddonSettings> settings) {
        return new SmbArchivalPlugin(settings, key -> "temporary-test-secret", configuration -> storage);
    }

    private record Context(Path archivePath, Map<Path, String> manifest, int compressionLevel,
                           List<String> processed) implements IArchivalPlugin.ArchivalContext {
        private Context(Path archivePath, Map<Path, String> manifest, int compressionLevel) {
            this(archivePath, manifest, compressionLevel, new ArrayList<>());
        }
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("ftbbackups-test"); }
        @Override public void notifyProcessingFile(String filename) { processed.add(filename); }
    }

    private record RestoreContext(Path archivePath, Path destinationFolder, List<String> processed)
            implements IArchivalPlugin.RestorationContext {
        @Override public org.slf4j.Logger logger() { return LoggerFactory.getLogger("ftbbackups-test"); }
        @Override public void notifyProcessingFile(String filename) { processed.add(filename); }
    }

    private static final class TestStorage implements Storage {
        private final Path root;
        private boolean failMove;
        private int closeCalls;
        private TestStorage(Path root) throws IOException { this.root = Files.createDirectories(root); }
        private Path resolve(RemotePath path) { Path result = root; for (String segment : path.segments()) result = result.resolve(segment); return result; }
        private List<String> files() throws IOException {
            try (var paths = Files.walk(root)) { return paths.filter(Files::isRegularFile).map(root::relativize).map(Path::toString).toList(); }
        }
        private void write(RemotePath path, byte[] bytes) throws IOException {
            Files.createDirectories(resolve(path).getParent()); Files.write(resolve(path), bytes);
        }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            try { return Files.newInputStream(resolve(path)); } catch (IOException e) { throw new StorageException(StorageException.Kind.NOT_FOUND, "missing", e); }
        }
        @Override public OutputStream openOutput(RemotePath path) throws StorageException { return openOutput(path, false); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
            Path file = resolve(path);
            try {
                Files.createDirectories(file.getParent());
                return Files.newOutputStream(file, overwrite ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING} : new StandardOpenOption[]{StandardOpenOption.CREATE_NEW});
            } catch (IOException e) { throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "open failed", e); }
        }
        @Override public boolean exists(RemotePath path) { return Files.exists(resolve(path)); }
        @Override public Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            Path file = resolve(path);
            if (!Files.exists(file)) return Optional.empty();
            try { boolean directory = Files.isDirectory(file); return Optional.of(new FileMetadata(path, directory, directory ? -1 : Files.size(file), Instant.EPOCH)); }
            catch (IOException e) { throw new StorageException("metadata", e); }
        }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            try (var children = Files.list(resolve(path))) {
                return children.map(child -> new FileMetadata(path.resolve(child.getFileName().toString()), Files.isDirectory(child), size(child), Instant.EPOCH)).toList();
            } catch (IOException e) { throw new StorageException("list", e); }
        }
        private long size(Path path) { try { return Files.isDirectory(path) ? -1 : Files.size(path); } catch (IOException e) { return -1; } }
        @Override public void createDirectories(RemotePath path) throws StorageException { try { Files.createDirectories(resolve(path)); } catch (IOException e) { throw new StorageException("mkdir", e); } }
        @Override public void delete(RemotePath path) throws StorageException { try { Files.deleteIfExists(resolve(path)); } catch (IOException e) { throw new StorageException("delete", e); } }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            if (failMove) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "move failed", null);
            try { Files.move(resolve(source), resolve(target), overwrite ? new StandardCopyOption[]{StandardCopyOption.REPLACE_EXISTING} : new StandardCopyOption[]{}); }
            catch (IOException e) { throw new StorageException("move", e); }
        }
        @Override public void close() { closeCalls++; }
    }
}
