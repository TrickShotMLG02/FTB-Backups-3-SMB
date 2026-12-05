package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RestoreArchivePreparerTest {
    private static final RemotePath ROOT = RemotePath.of("");
    @TempDir Path temp;

    @Test void existingLocalArchiveIsValidatedBorrowedAndNeverOpensStorage() throws Exception {
        byte[] zip = zip("local world");
        Path backups = Files.createDirectory(temp.resolve("backups"));
        Path archive = Files.write(backups.resolve("local.zip"), zip);
        AtomicInteger settingsReads = new AtomicInteger();
        AtomicInteger storageOpens = new AtomicInteger();
        RestoreArchivePreparer preparer = preparer(() -> { settingsReads.incrementAndGet(); return settings("secret"); },
                ignored -> "env-secret", configuration -> { storageOpens.incrementAndGet(); throw new AssertionError(); },
                temp.resolve("staging"));

        try (PreparedRestoreArchive prepared = preparer.prepare(archive)) {
            assertEquals(archive.toAbsolutePath().normalize(), prepared.archive());
            assertEquals(PreparedRestoreArchive.Source.BORROWED_LOCAL, prepared.source());
            assertTrue(prepared.downloadResult().isEmpty());
        }

        assertArrayEquals(zip, Files.readAllBytes(archive));
        assertEquals(0, settingsReads.get());
        assertEquals(0, storageOpens.get());
        assertFalse(Files.exists(temp.resolve("staging")));
    }

    @Test void corruptLocalArchiveAndUnsafeLocalTypesDoNotTriggerRemoteFallback() throws Exception {
        Path corrupt = Files.write(temp.resolve("corrupt.zip"), new byte[]{1, 2, 3});
        Path directory = Files.createDirectory(temp.resolve("directory.zip"));
        AtomicInteger opens = new AtomicInteger();
        RestoreArchivePreparer preparer = preparer(settings("secret"), ignored -> null,
                configuration -> { opens.incrementAndGet(); throw new AssertionError(); }, temp.resolve("staging"));

        assertEquals(RestoreArchivePreparer.Reason.INVALID_LOCAL_ARCHIVE,
                assertThrows(RestoreArchivePreparer.PreparationException.class, () -> preparer.prepare(corrupt)).reason());
        assertEquals(RestoreArchivePreparer.Reason.UNSAFE_LOCAL_ARCHIVE,
                assertThrows(RestoreArchivePreparer.PreparationException.class, () -> preparer.prepare(directory)).reason());
        assertEquals(0, opens.get());

        Path target = temp.resolve("linked.zip");
        try { Files.createSymbolicLink(target, corrupt); }
        catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            Assumptions.abort("Symbolic links are unavailable on this filesystem");
        }
        assertEquals(RestoreArchivePreparer.Reason.UNSAFE_LOCAL_ARCHIVE,
                assertThrows(RestoreArchivePreparer.PreparationException.class, () -> preparer.prepare(target)).reason());
        assertEquals(0, opens.get());
    }

    @Test void missingLocalArchivePreparesExactManagedRemoteCopyAndCleansOwnedStaging() throws Exception {
        MemoryRemote remote = new MemoryRemote();
        byte[] archiveBytes = zip("remote marker");
        putManaged(remote, "exact backup.zip", archiveBytes, "owner");
        Map<String, byte[]> remoteBefore = remote.snapshotFiles();
        Path staging = temp.resolve("private-staging");
        Files.createDirectories(staging);
        Files.writeString(staging.resolve("unrelated.keep"), "preserve me");
        Path local = temp.resolve("ftbbackups3").resolve("exact backup.zip");
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger closes = new AtomicInteger();
        RestoreArchivePreparer preparer = preparer(settings("direct-secret"), ignored -> "environment-secret", config -> {
            opens.incrementAndGet();
            assertEquals("environment-secret", config.password());
            return new MemoryStorage(remote, closes);
        }, staging);

        PreparedRestoreArchive prepared = preparer.prepare(local);
        Path operationDirectory = prepared.archive().getParent();
        assertEquals(PreparedRestoreArchive.Source.VERIFIED_REMOTE, prepared.source());
        assertEquals("exact backup.zip", prepared.archive().getFileName().toString());
        assertEquals(archiveBytes.length, Files.size(prepared.archive()));
        assertEquals(digest(archiveBytes), prepared.downloadResult().orElseThrow().actualSha256().orElseThrow());
        assertTrue(prepared.downloadResult().orElseThrow().zipValidated());
        assertEquals(staging.toAbsolutePath().normalize(), operationDirectory.getParent());
        PreparedRestoreArchive secondPrepared = preparer.prepare(local);
        assertNotEquals(operationDirectory, secondPrepared.archive().getParent(), "each preparation owns a unique directory");
        secondPrepared.close();
        assertEquals(2, opens.get());
        assertEquals(2, closes.get(), "each operation closes its storage before returning a prepared handle");
        assertEquals(remoteBefore.keySet(), remote.snapshotFiles().keySet());
        assertArrayEquals(remoteBefore.get(".ftbbackupssmb/owner/exact backup.zip.record"),
                remote.snapshotFiles().get(".ftbbackupssmb/owner/exact backup.zip.record"));

        prepared.close();
        prepared.close();
        assertFalse(Files.exists(operationDirectory));
        assertTrue(Files.isDirectory(staging), "the configured staging root is not operation-owned");
        assertEquals("preserve me", Files.readString(staging.resolve("unrelated.keep")));
        assertEquals(remoteBefore.keySet(), remote.snapshotFiles().keySet());
        Map<String, byte[]> remoteAfter = remote.snapshotFiles();
        remoteBefore.forEach((name, bytes) -> assertArrayEquals(bytes, remoteAfter.get(name), name));
    }

    @Test void remotePreparationRequiresExactCompleteManagedInventoryAndIntegrity() throws Exception {
        MemoryRemote remote = new MemoryRemote();
        Path staging = temp.resolve("failure-staging");
        RestoreArchivePreparer preparer = preparer(settings("secret"), ignored -> null,
                config -> new MemoryStorage(remote, new AtomicInteger()), staging);
        Path absent = temp.resolve("backups/missing.zip");
        assertEquals(RestoreArchivePreparer.Reason.INVALID_REMOTE_SELECTION,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/incomplete.zip.part"))).reason());
        assertEquals(RestoreArchivePreparer.Reason.INVALID_REMOTE_SELECTION,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/incomplete.zip.PART"))).reason());
        assertEquals(RestoreArchivePreparer.Reason.REMOTE_ARCHIVE_MISSING,
                assertThrows(RestoreArchivePreparer.PreparationException.class, () -> preparer.prepare(absent)).reason());

        putUnmanaged(remote, "unmanaged.zip", zip("untrusted"));
        assertEquals(RestoreArchivePreparer.Reason.UNMANAGED_ARCHIVE,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/unmanaged.zip"))).reason());

        byte[] original = zip("same-length");
        putManaged(remote, "corrupt.zip", original, "owner");
        byte[] replacement = zip("different!!");
        assertEquals(original.length, replacement.length);
        remote.write(RemotePath.of("corrupt.zip"), replacement);
        assertEquals(RestoreArchivePreparer.Reason.INTEGRITY_FAILURE,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/corrupt.zip"))).reason());

        remote.failRootListing = true;
        assertEquals(RestoreArchivePreparer.Reason.INCOMPLETE_REMOTE_INVENTORY,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/unmanaged.zip"))).reason());
        assertEquals(List.of(), children(staging));
    }

    @Test void invalidRemoteZipAuthenticationAndStorageCloseFailuresAreConservative() throws Exception {
        MemoryRemote remote = new MemoryRemote();
        byte[] invalidZip = new byte[]{7, 8, 9};
        putManaged(remote, "not-a-zip.zip", invalidZip, "owner");
        Path staging = temp.resolve("close-staging");
        RestoreArchivePreparer invalidZipPreparer = preparer(settings("secret"), ignored -> null,
                config -> new MemoryStorage(remote, new AtomicInteger()), staging);
        assertEquals(RestoreArchivePreparer.Reason.INVALID_REMOTE_ARCHIVE,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> invalidZipPreparer.prepare(temp.resolve("backups/not-a-zip.zip"))).reason());
        assertEquals(List.of(), children(staging));

        RestoreArchivePreparer missingCredentials = preparer(settings(""), ignored -> null,
                config -> { throw new AssertionError("must not open storage without credentials"); }, temp.resolve("missing-creds"));
        assertEquals(RestoreArchivePreparer.Reason.MISSING_CREDENTIALS,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> missingCredentials.prepare(temp.resolve("backups/not-a-zip.zip"))).reason());

        putManaged(remote, "close-ok.zip", zip("close test"), "owner");
        RestoreArchivePreparer closeFailure = preparer(settings("secret"), ignored -> null,
                config -> new MemoryStorage(remote, new AtomicInteger(), true), staging);
        var exception = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> closeFailure.prepare(temp.resolve("backups/close-ok.zip")));
        assertEquals(RestoreArchivePreparer.Reason.STORAGE_CLOSE_FAILED, exception.reason());
        assertEquals(List.of(), children(staging), "a prepared archive is discarded when storage close fails");

        RestoreArchivePreparer badCredentials = preparer(settings("wrong-secret"), ignored -> null,
                config -> { throw new StorageException(StorageException.Kind.AUTHENTICATION_FAILED,
                        "credential-bearing wrong-secret detail", null); }, temp.resolve("auth-staging"));
        var auth = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> badCredentials.prepare(temp.resolve("backups/anything.zip")));
        assertEquals(RestoreArchivePreparer.Reason.AUTHENTICATION_FAILED, auth.reason());
        assertFalse(auth.toString().contains("wrong-secret"));

        Path fatalStaging = temp.resolve("fatal-staging");
        RestoreArchivePreparer fatalFactory = preparer(settings("secret"), ignored -> null,
                config -> { throw new AssertionError("fatal factory failure"); }, fatalStaging);
        assertThrows(AssertionError.class, () -> fatalFactory.prepare(temp.resolve("backups/fatal.zip")));
        assertEquals(List.of(), children(fatalStaging), "fatal storage creation still cleans this operation's staging directory");
    }

    @Test void ambiguousOwnershipIsRejectedAndAValidRecordWorksWithRetentionDisabled() throws Exception {
        MemoryRemote remote = new MemoryRemote();
        byte[] zip = zip("owned");
        putManaged(remote, "backup.zip", zip, "first");
        new BackupOwnershipStore(new MemoryStorage(remote, new AtomicInteger()), ROOT, "second")
                .publish(new ManagedBackup("second", RemotePath.of("backup.zip"), Instant.parse("2026-01-02T00:00:00Z"), zip.length, digest(zip)));
        RestoreArchivePreparer preparer = preparer(settingsWithRetentionDisabled(), ignored -> null,
                config -> new MemoryStorage(remote, new AtomicInteger()), temp.resolve("ambiguous-staging"));
        assertEquals(RestoreArchivePreparer.Reason.OWNERSHIP_UNAVAILABLE,
                assertThrows(RestoreArchivePreparer.PreparationException.class,
                        () -> preparer.prepare(temp.resolve("backups/backup.zip"))).reason());

        MemoryRemote singlyOwned = new MemoryRemote();
        putManaged(singlyOwned, "backup.zip", zip, "first");
        RestoreArchivePreparer noRetention = preparer(settingsWithRetentionDisabled(), ignored -> null,
                config -> new MemoryStorage(singlyOwned, new AtomicInteger()), temp.resolve("no-retention-staging"));
        try (PreparedRestoreArchive prepared = noRetention.prepare(temp.resolve("backups/backup.zip"))) {
            assertEquals(PreparedRestoreArchive.Source.VERIFIED_REMOTE, prepared.source());
        }
    }

    private RestoreArchivePreparer preparer(SmbAddonSettings settings, java.util.function.Function<String, String> environment,
                                             SmbArchivalWorkflow.StorageFactory factory, Path staging) {
        return preparer(() -> settings, environment, factory, staging);
    }

    private RestoreArchivePreparer preparer(java.util.function.Supplier<SmbAddonSettings> settings,
                                             java.util.function.Function<String, String> environment,
                                             SmbArchivalWorkflow.StorageFactory factory, Path staging) {
        return new RestoreArchivePreparer(settings, environment, factory, staging);
    }

    private static SmbAddonSettings settings(String password) {
        return new SmbAddonSettings("server", 445, "share", "", "", "backup", "TEST_PASSWORD", password,
                5, 15, false, false, VerificationPolicy.SHA256, false);
    }

    private static SmbAddonSettings settingsWithRetentionDisabled() { return settings("secret"); }

    private static void putManaged(MemoryRemote remote, String filename, byte[] bytes, String owner) throws Exception {
        remote.write(RemotePath.of(filename), bytes);
        new BackupOwnershipStore(new MemoryStorage(remote, new AtomicInteger()), ROOT, owner)
                .publish(new ManagedBackup(owner, RemotePath.of(filename), Instant.parse("2026-01-01T00:00:00Z"), bytes.length, digest(bytes)));
    }

    private static void putUnmanaged(MemoryRemote remote, String filename, byte[] bytes) throws IOException {
        remote.write(RemotePath.of(filename), bytes);
    }

    private static byte[] zip(String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("world/marker.txt"));
            zip.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return bytes.toByteArray();
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static List<Path> children(Path directory) throws IOException {
        if (!Files.exists(directory)) return List.of();
        try (var stream = Files.list(directory)) { return stream.toList(); }
    }

    private static final class MemoryRemote {
        final Map<String, byte[]> files = new HashMap<>();
        final Set<String> directories = new HashSet<>(Set.of(""));
        volatile boolean failRootListing;
        void write(RemotePath path, byte[] bytes) throws IOException {
            createDirectories(path.parent().orElse(ROOT));
            files.put(path.toString(), bytes.clone());
        }
        void createDirectories(RemotePath path) {
            StringBuilder current = new StringBuilder();
            for (String part : path.segments()) {
                if (!current.isEmpty()) current.append('/');
                current.append(part);
                directories.add(current.toString());
            }
        }
        Map<String, byte[]> snapshotFiles() {
            Map<String, byte[]> result = new TreeMap<>();
            files.forEach((name, content) -> result.put(name, content.clone()));
            return result;
        }
    }

    private static final class MemoryStorage implements Storage {
        private final MemoryRemote remote;
        private final AtomicInteger closes;
        private final boolean failClose;
        private boolean closed;
        MemoryStorage(MemoryRemote remote, AtomicInteger closes) { this(remote, closes, false); }
        MemoryStorage(MemoryRemote remote, AtomicInteger closes, boolean failClose) {
            this.remote = remote; this.closes = closes; this.failClose = failClose;
        }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            byte[] data = remote.files.get(path.toString());
            if (data == null) throw new StorageException(StorageException.Kind.NOT_FOUND, "missing", null);
            return new ByteArrayInputStream(data);
        }
        @Override public OutputStream openOutput(RemotePath path) { return openOutput(path, false); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) {
            return new ByteArrayOutputStream() {
                @Override public void close() throws IOException {
                    super.close();
                    if (!overwrite && remote.files.containsKey(path.toString()))
                        throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "exists", null);
                    remote.createDirectories(path.parent().orElse(ROOT));
                    remote.files.put(path.toString(), toByteArray());
                }
            };
        }
        @Override public boolean exists(RemotePath path) {
            return remote.files.containsKey(path.toString()) || remote.directories.contains(path.toString());
        }
        @Override public Optional<FileMetadata> metadata(RemotePath path) {
            byte[] bytes = remote.files.get(path.toString());
            if (bytes != null) return Optional.of(new FileMetadata(path, false, bytes.length, Instant.EPOCH));
            return remote.directories.contains(path.toString())
                    ? Optional.of(new FileMetadata(path, true, -1, Instant.EPOCH)) : Optional.empty();
        }
        @Override public List<FileMetadata> list(RemotePath directory) throws StorageException {
            if (remote.failRootListing && directory.equals(ROOT))
                throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "listing denied", null);
            if (!remote.directories.contains(directory.toString()))
                throw new StorageException(StorageException.Kind.NOT_FOUND, "missing directory", null);
            List<FileMetadata> entries = new ArrayList<>();
            remote.files.keySet().stream().map(RemotePath::of).filter(path -> path.parent().filter(directory::equals).isPresent())
                    .forEach(path -> entries.add(metadata(path).orElseThrow()));
            remote.directories.stream().filter(name -> !name.isEmpty()).map(RemotePath::of)
                    .filter(path -> path.parent().filter(directory::equals).isPresent())
                    .forEach(path -> entries.add(new FileMetadata(path, true, -1, Instant.EPOCH)));
            return entries;
        }
        @Override public void createDirectories(RemotePath path) { remote.createDirectories(path); }
        @Override public void delete(RemotePath path) { remote.files.remove(path.toString()); remote.directories.remove(path.toString()); }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            byte[] bytes = remote.files.remove(source.toString());
            if (bytes == null || (!overwrite && remote.files.containsKey(target.toString())))
                throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "move failed", null);
            remote.createDirectories(target.parent().orElse(ROOT));
            remote.files.put(target.toString(), bytes);
        }
        @Override public void close() throws StorageException {
            if (!closed) {
                closed = true;
                closes.incrementAndGet();
                if (failClose) throw new StorageException(StorageException.Kind.OTHER, "close failed", null);
            }
        }
    }
}
