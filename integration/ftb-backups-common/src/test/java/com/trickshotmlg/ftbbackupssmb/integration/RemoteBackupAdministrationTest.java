package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.*;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RemoteBackupAdministrationTest {
    private static final RemotePath REMOTE_DIR = RemotePath.of("");
    @TempDir Path temp;

    @Test void inventoryInspectionVerificationAndDownloadReuseDomainServices() throws Exception {
        State state = new State(temp.resolve("remote"));
        putBackup(state, "managed.zip", "restore-marker", true);
        putBackup(state, "unmanaged.zip", "unmanaged-marker", false);
        Path downloads = Files.createDirectory(temp.resolve("downloads"));
        RemoteBackupAdministration operations = admin(settings(REMOTE_DIR.toString(), "direct-secret", ""),
                ignored -> null, state, downloads);

        var inventory = operations.execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS, inventory.outcome());
        assertEquals(2, inventory.value().orElseThrow().entries().size());
        assertFalse(inventory.value().orElseThrow().entries().stream().anyMatch(e -> e.path().toString().endsWith(".part")));

        var inspected = operations.execute(RemoteBackupAdministration.inspect("unmanaged.zip"));
        assertEquals(RemoteBackupEntry.Status.UNMANAGED, inspected.value().orElseThrow().entry().orElseThrow().status());
        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS, inspected.outcome());

        var verified = operations.execute(RemoteBackupAdministration.verify("managed.zip"));
        assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, verified.value().orElseThrow().status());
        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS, verified.outcome());

        var downloaded = operations.execute(RemoteBackupAdministration.download("managed.zip"));
        assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, downloaded.value().orElseThrow().status());
        assertEquals("managed.zip", downloaded.value().orElseThrow().localArchive().orElseThrow().getFileName().toString());
        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS, downloaded.outcome());
        assertEquals(4, state.opens.get(), "each independent operation opens its own connection");
        assertEquals(4, state.closes.get(), "each operation closes its owned connection");
        assertEquals("direct-secret", state.lastConfiguration.get().password());
    }

    @Test void unmanagedAndMissingSelectionsRemainUnsuccessfulAndDoNotModifyRemoteState() throws Exception {
        State state = new State(temp.resolve("unmanaged-remote"));
        putBackup(state, "unmanaged.zip", "unmanaged", false);
        Path downloads = Files.createDirectory(temp.resolve("unmanaged-downloads"));
        RemoteBackupAdministration operations = admin(settings("archives", "direct", ""), ignored -> null, state, downloads);
        List<String> before = state.files();

        var verify = operations.execute(RemoteBackupAdministration.verify("unmanaged.zip"));
        assertEquals(RemoteBackupOperationResult.Outcome.DOMAIN_UNSUCCESSFUL, verify.outcome());
        assertEquals(RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE, verify.value().orElseThrow().status());
        var download = operations.execute(RemoteBackupAdministration.download("unmanaged.zip"));
        assertEquals(RemoteBackupDownloadResult.Status.UNMANAGED_ARCHIVE, download.value().orElseThrow().status());
        assertTrue(download.value().orElseThrow().localArchive().isEmpty());
        assertEquals(RemoteBackupOperationResult.FailureKind.ARCHIVE_NOT_FOUND,
                operations.execute(RemoteBackupAdministration.verify("missing.zip")).failure().orElseThrow().kind());
        assertEquals(before, state.files());
        assertEquals(0, state.mutations);
    }

    @Test void inspectionRejectsUnsafeNamesBeforeOpeningStorage() throws Exception {
        State state = new State(temp.resolve("unsafe-inspection-remote"));
        RemoteBackupAdministration operations = admin(settings("archives", "direct", ""), ignored -> null, state,
                Files.createDirectory(temp.resolve("unsafe-inspection-downloads")));

        var result = operations.execute(RemoteBackupAdministration.inspect("../backup.zip"));

        assertEquals(RemoteBackupOperationResult.FailureKind.INVALID_SELECTION, result.failure().orElseThrow().kind());
        assertEquals(0, state.opens.get(), "invalid names are rejected before creating a storage connection");
    }

    @Test void retentionSettingsDoNotGateReadOnlyInventoryAndIncompleteInventoryIsPreserved() throws Exception {
        State state = new State(temp.resolve("incomplete-remote"));
        putBackup(state, "managed.zip", "managed", true);
        SmbAddonSettings retentionInvalid = new SmbAddonSettings("server", 445, "share", "archives", "", "backup", "", "pass",
                5, 15, false, false, VerificationPolicy.SIZE, false, true, "", 0, -1, 0);
        RemoteBackupAdministration operations = admin(retentionInvalid, ignored -> null, state,
                Files.createDirectory(temp.resolve("incomplete-downloads")));
        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS,
                operations.execute(RemoteBackupAdministration.inventory()).outcome());

        state.failListing = true;
        var partial = operations.execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.Outcome.DOMAIN_UNSUCCESSFUL, partial.outcome());
        assertFalse(partial.value().orElseThrow().complete());
        assertTrue(partial.value().orElseThrow().diagnostics().getFirst().storageFailure().isPresent());
        assertEquals(2, state.closes.get());
    }

    @Test void invalidConfigurationMissingCredentialsAndEnvironmentPrecedenceAreActionable() throws Exception {
        State state = new State(temp.resolve("config-remote"));
        Path downloads = Files.createDirectory(temp.resolve("config-downloads"));
        RemoteBackupAdministration missing = admin(settings("archives", "", ""), ignored -> null, state, downloads);
        var credentials = missing.execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.FailureKind.MISSING_CREDENTIALS, credentials.failure().orElseThrow().kind());
        assertEquals(0, state.opens.get());

        SmbAddonSettings invalid = settings("../invalid", "password", "");
        var invalidResult = admin(invalid, ignored -> null, state, downloads).execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.FailureKind.INVALID_CONFIGURATION, invalidResult.failure().orElseThrow().kind());

        SmbAddonSettings envSettings = settings("archives", "direct-fallback", "TEST_PASSWORD");
        admin(envSettings, ignored -> "environment-wins", state, downloads).execute(RemoteBackupAdministration.inventory());
        assertEquals("environment-wins", state.lastConfiguration.get().password());
        SmbAddonSettings fallbackSettings = settings("archives", "direct-fallback", "TEST_PASSWORD");
        admin(fallbackSettings, ignored -> "", state, downloads).execute(RemoteBackupAdministration.inventory());
        assertEquals("direct-fallback", state.lastConfiguration.get().password());
        assertFalse(credentials.toString().contains("direct-fallback"));
    }

    @Test void storageCreationFailureIsReportedWithoutExposingConnectionDetails() throws Exception {
        Path downloads = Files.createDirectory(temp.resolve("open-failure-downloads"));
        RemoteBackupAdministration operations = new RemoteBackupAdministration(
                () -> settings("archives", "direct-secret", ""), ignored -> null,
                configuration -> { throw new StorageException(StorageException.Kind.CONNECTION_FAILED,
                        "connection failed for direct-secret", null); }, downloads);

        var result = operations.execute(RemoteBackupAdministration.inventory());

        assertEquals(RemoteBackupOperationResult.FailureKind.STORAGE_CREATION_FAILED,
                result.failure().orElseThrow().kind());
        assertEquals(Optional.of(StorageException.Kind.CONNECTION_FAILED),
                result.failure().orElseThrow().storageKind());
        assertFalse(result.toString().contains("direct-secret"));
    }

    @Test void authenticationStorageFailuresAndCleanupFailuresPreserveUsefulResults() throws Exception {
        State state = new State(temp.resolve("failure-remote"));
        putBackup(state, "managed.zip", "cleaned", true);
        Path downloads = Files.createDirectory(temp.resolve("failure-downloads"));
        RemoteBackupAdministration wrongPassword = admin(settings("archives", "wrong-password", ""), ignored -> null, state, downloads);
        var auth = wrongPassword.execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.FailureKind.AUTHENTICATION_FAILED, auth.failure().orElseThrow().kind());

        state.failListing = true;
        var listFailure = admin(settings("archives", "direct", ""), ignored -> null, state, downloads)
                .execute(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationResult.Outcome.DOMAIN_UNSUCCESSFUL, listFailure.outcome());
        assertEquals(1, state.closes.get());
        state.failListing = false;

        state.failClose = true;
        var download = admin(settings("archives", "direct", ""), ignored -> null, state, downloads)
                .execute(RemoteBackupAdministration.download("managed.zip"));
        RemoteBackupDownloadResult domain = download.value().orElseThrow();
        assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, domain.status());
        assertTrue(Files.isRegularFile(domain.localArchive().orElseThrow()));
        assertEquals(RemoteBackupOperationResult.Outcome.RESOURCE_CLEANUP_FAILED, download.outcome());
        assertEquals(RemoteBackupOperationResult.FailureKind.STORAGE_CLOSE_FAILED, download.closeFailure().orElseThrow().kind());
        assertEquals(2, state.closes.get());
    }

    @Test void invalidExactNamesAndDestinationCollisionsDoNotSelectOrOverwriteFiles() throws Exception {
        State state = new State(temp.resolve("safe-name-remote"));
        putBackup(state, "managed.zip", "safe", true);
        Path downloads = Files.createDirectory(temp.resolve("safe-name-downloads"));
        Path existing = Files.writeString(downloads.resolve("managed.zip"), "preserve existing");
        RemoteBackupAdministration operations = admin(settings("archives", "pass", ""), ignored -> null, state, downloads);
        var collision = operations.execute(RemoteBackupAdministration.download("managed.zip"));
        assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS, collision.value().orElseThrow().status());
        assertEquals("preserve existing", Files.readString(existing));
        var traversal = operations.execute(RemoteBackupAdministration.verify("../managed.zip"));
        assertEquals(RemoteBackupOperationResult.FailureKind.INVALID_SELECTION, traversal.failure().orElseThrow().kind());
        assertEquals(0, state.mutations);
    }

    @Test void verifiedDownloadCreatesOnlyItsConfiguredMissingDestinationDirectory() throws Exception {
        State state = new State(temp.resolve("new-download-remote"));
        putBackup(state, "managed.zip", "safe", true);
        Path downloads = temp.resolve("server/ftbbackupssmb/downloads");
        assertFalse(Files.exists(downloads));

        var result = admin(settings("archives", "pass", ""), ignored -> null, state, downloads)
                .execute(RemoteBackupAdministration.download("managed.zip"));

        assertEquals(RemoteBackupOperationResult.Outcome.SUCCESS, result.outcome());
        assertTrue(Files.isDirectory(downloads));
        assertTrue(Files.isRegularFile(downloads.resolve("managed.zip")));
    }

    @Test void asynchronousOperationsUseDedicatedWorkerCaptureSettingsAndRejectConcurrentWork() throws Exception {
        State first = new State(temp.resolve("async-first"));
        State second = new State(temp.resolve("async-second"));
        CountDownLatch environmentEntered = new CountDownLatch(1);
        CountDownLatch releaseEnvironment = new CountDownLatch(1);
        AtomicReference<SmbAddonSettings> current = new AtomicReference<>(settings("archives", "first-password", "BLOCK"));
        AtomicReference<Thread> operationThread = new AtomicReference<>();
        var admin = new RemoteBackupAdministration(current::get, name -> {
            environmentEntered.countDown();
            awaitIgnoringInterrupts(releaseEnvironment);
            return "captured-environment-password";
        }, configuration -> {
            operationThread.set(Thread.currentThread());
            if (configuration.directory().equals(RemotePath.of("archives"))) {
                first.lastConfiguration.set(configuration);
                return new LocalStorage(first);
            }
            return new LocalStorage(second);
        }, Files.createDirectory(temp.resolve("async-downloads")));
        try (RemoteBackupOperationManager manager = new RemoteBackupOperationManager(admin)) {
            assertFalse(manager.status().active());
            assertFalse(manager.status().shuttingDown());
            var accepted = manager.submit(RemoteBackupAdministration.inventory());
            assertEquals(RemoteBackupOperationManager.SubmissionStatus.ACCEPTED, accepted.status());
            assertTrue(environmentEntered.await(5, TimeUnit.SECONDS));
            assertTrue(manager.status().active());
            assertEquals(RemoteBackupAdministration.Kind.INVENTORY, manager.status().operation().orElseThrow());
            current.set(settings("new-archives", "second-password", ""));
            var busy = manager.submit(RemoteBackupAdministration.inventory());
            assertEquals(RemoteBackupOperationManager.SubmissionStatus.REJECTED_BUSY, busy.status());
            releaseEnvironment.countDown();
            var completion = accepted.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED, completion.status());
            assertEquals("ftbbackupssmb-admin-operation", operationThread.get().getName());
            assertNotEquals(Thread.currentThread(), operationThread.get());
            assertEquals(RemotePath.of("archives"), first.lastConfiguration.get().directory());
            assertTrue(manager.shutdown(java.time.Duration.ofSeconds(2)).terminated());
            assertEquals(RemoteBackupOperationManager.SubmissionStatus.REJECTED_SHUTDOWN,
                    manager.submit(RemoteBackupAdministration.inventory()).status());
            assertTrue(manager.shutdown(java.time.Duration.ZERO).terminated(), "repeated shutdown is safe");
        } finally { releaseEnvironment.countDown(); }
    }

    @Test void failuresAndThrowingCompletionObserversReleaseTheOperationSlot() throws Exception {
        State state = new State(temp.resolve("async-failure"));
        Path downloads = Files.createDirectory(temp.resolve("async-failure-downloads"));
        AtomicReference<SmbAddonSettings> settings = new AtomicReference<>(settings("archives", "", ""));
        RemoteBackupOperationManager manager = new RemoteBackupOperationManager(admin(settings::get, ignored -> null, state, downloads));
        var missing = manager.submit(RemoteBackupAdministration.inventory());
        var missingCompletion = missing.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(RemoteBackupOperationManager.CompletionStatus.FAILED, missingCompletion.status());
        settings.set(settings("archives", "valid", ""));
        state.failListing = true;
        var partial = manager.submit(RemoteBackupAdministration.inventory());
        assertEquals(RemoteBackupOperationManager.CompletionStatus.DOMAIN_UNSUCCESSFUL,
                partial.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
        state.failListing = false;
        var success = manager.submit(RemoteBackupAdministration.inventory());
        CompletableFuture<Void> observer = success.completion().orElseThrow().thenAccept(value -> {
            throw new IllegalStateException("observer failure");
        }).toCompletableFuture();
        assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED,
                success.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
        assertThrows(ExecutionException.class, () -> observer.get(5, TimeUnit.SECONDS));
        assertEquals(RemoteBackupOperationManager.CancellationRequest.ALREADY_FINISHED, success.requestCancellation());
        assertTrue(manager.shutdown(java.time.Duration.ofSeconds(2)).terminated());
    }

    @Test void shutdownReportsCancellationRequestSeparatelyFromWorkerTermination() throws Exception {
        State state = new State(temp.resolve("shutdown-active"));
        Files.createDirectories(state.resolve(REMOTE_DIR));
        CountDownLatch listing = new CountDownLatch(1);
        CountDownLatch releaseListing = new CountDownLatch(1);
        state.blockListing = listing;
        state.releaseListing = releaseListing;
        Path downloads = Files.createDirectory(temp.resolve("shutdown-downloads"));
        RemoteBackupOperationManager manager = new RemoteBackupOperationManager(admin(settings("archives", "pass", ""),
                ignored -> null, state, downloads));
        var accepted = manager.submit(RemoteBackupAdministration.inventory());
        assertTrue(listing.await(5, TimeUnit.SECONDS));

        var stopped = manager.shutdown(java.time.Duration.ofMillis(20));

        assertFalse(stopped.terminated());
        assertTrue(stopped.cancellationRequested());
        assertTrue(manager.status().shuttingDown());
        assertEquals(RemoteBackupOperationManager.SubmissionStatus.REJECTED_SHUTDOWN,
                manager.submit(RemoteBackupAdministration.inventory()).status());
        releaseListing.countDown();
        var completion = accepted.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertTrue(completion.cancellationRequested());
        assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED, completion.status(),
                "an interruption request is not reported as cancellation when the worker completed normally");
        assertEquals(1, state.opens.get(), "shutdown must not leave a queued second operation to run");
        assertEquals(1, state.closes.get(), "the worker closes its owned storage after it exits");
        assertTrue(manager.shutdown(java.time.Duration.ofSeconds(2)).terminated());
    }

    @Test void independentManagersCanExecuteAtTheSameTime() throws Exception {
        State first = new State(temp.resolve("parallel-one"));
        State second = new State(temp.resolve("parallel-two"));
        CountDownLatch bothOpen = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        var one = new RemoteBackupAdministration(() -> settings("archives", "pass", ""), ignored -> null, configuration -> {
            bothOpen.countDown(); awaitIgnoringInterrupts(release); return new LocalStorage(first);
        }, Files.createDirectory(temp.resolve("parallel-downloads-one")));
        var two = new RemoteBackupAdministration(() -> settings("archives", "pass", ""), ignored -> null, configuration -> {
            bothOpen.countDown(); awaitIgnoringInterrupts(release); return new LocalStorage(second);
        }, Files.createDirectory(temp.resolve("parallel-downloads-two")));
        try (RemoteBackupOperationManager managerOne = new RemoteBackupOperationManager(one);
             RemoteBackupOperationManager managerTwo = new RemoteBackupOperationManager(two)) {
            var submissionOne = managerOne.submit(RemoteBackupAdministration.inventory());
            var submissionTwo = managerTwo.submit(RemoteBackupAdministration.inventory());
            assertTrue(bothOpen.await(5, TimeUnit.SECONDS));
            release.countDown();
            assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED,
                    submissionOne.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
            assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED,
                    submissionTwo.completion().orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS).status());
        } finally { release.countDown(); }
    }

    private RemoteBackupAdministration admin(SmbAddonSettings settings, java.util.function.Function<String, String> environment,
                                              State state, Path downloads) {
        return admin(() -> settings, environment, state, downloads);
    }
    private RemoteBackupAdministration admin(java.util.function.Supplier<SmbAddonSettings> settings,
                                              java.util.function.Function<String, String> environment, State state, Path downloads) {
        return new RemoteBackupAdministration(settings, environment, configuration -> {
            state.opens.incrementAndGet();
            state.lastConfiguration.set(configuration);
            if (configuration.password().equals("wrong-password"))
                throw new StorageException(StorageException.Kind.AUTHENTICATION_FAILED, "credentials intentionally rejected", null);
            return new LocalStorage(state);
        }, downloads);
    }

    private static SmbAddonSettings settings(String directory, String password, String passwordEnvironment) {
        return new SmbAddonSettings("server", 445, "share", directory, "", "backup", passwordEnvironment, password,
                5, 15, false, false, VerificationPolicy.SHA256, false);
    }

    private static void putBackup(State state, String filename, String marker, boolean managed) throws Exception {
        LocalStorage storage = new LocalStorage(state);
        storage.createDirectories(REMOTE_DIR);
        byte[] zip = zip(marker);
        state.write(REMOTE_DIR.resolve(filename), zip);
        if (managed) new BackupOwnershipStore(storage, REMOTE_DIR, "owner")
                .publish(new ManagedBackup("owner", RemotePath.of(filename), Instant.parse("2026-01-01T00:00:00Z"), zip.length, digest(zip)));
        state.mutations = 0;
    }

    private static byte[] zip(String marker) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("world/marker.txt")); zip.write(marker.getBytes()); zip.closeEntry();
        }
        return bytes.toByteArray();
    }
    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) try { latch.await(); break; } catch (InterruptedException ignored) { interrupted = true; }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static final class State {
        final Path root;
        final AtomicInteger opens = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final AtomicReference<SmbConfiguration> lastConfiguration = new AtomicReference<>();
        volatile boolean failClose;
        volatile boolean failListing;
        volatile int mutations;
        volatile CountDownLatch blockListing;
        volatile CountDownLatch releaseListing;
        State(Path root) throws IOException { this.root = Files.createDirectories(root); }
        Path resolve(RemotePath path) { Path target = root; for (String segment : path.segments()) target = target.resolve(segment); return target; }
        void write(RemotePath path, byte[] bytes) throws IOException {
            Path file = resolve(path); Files.createDirectories(file.getParent()); Files.write(file, bytes);
        }
        List<String> files() throws IOException {
            try (var files = Files.walk(root)) { return files.filter(Files::isRegularFile).map(root::relativize).map(Path::toString).sorted().toList(); }
        }
    }

    private static final class LocalStorage implements Storage {
        private final State state;
        LocalStorage(State state) { this.state = state; }
        @Override public InputStream openInput(RemotePath path) throws StorageException {
            try { return Files.newInputStream(state.resolve(path)); }
            catch (IOException failure) { throw new StorageException(StorageException.Kind.NOT_FOUND, "missing file", failure); }
        }
        @Override public OutputStream openOutput(RemotePath path) throws StorageException { return openOutput(path, false); }
        @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
            Path file = state.resolve(path);
            try {
                Files.createDirectories(file.getParent());
                return Files.newOutputStream(file, overwrite
                        ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING}
                        : new StandardOpenOption[]{StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE});
            } catch (IOException failure) { throw new StorageException(StorageException.Kind.OTHER, "open output failed", failure); }
        }
        @Override public boolean exists(RemotePath path) { return Files.exists(state.resolve(path)); }
        @Override public Optional<FileMetadata> metadata(RemotePath path) throws StorageException {
            Path file = state.resolve(path);
            if (!Files.exists(file)) return Optional.empty();
            try {
                boolean directory = Files.isDirectory(file);
                return Optional.of(new FileMetadata(path, directory, directory ? -1 : Files.size(file), Files.getLastModifiedTime(file).toInstant()));
            } catch (IOException failure) { throw new StorageException("metadata failed", failure); }
        }
        @Override public List<FileMetadata> list(RemotePath path) throws StorageException {
            if (state.failListing && path.equals(REMOTE_DIR)) throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "list denied", null);
            if (state.blockListing != null && path.equals(REMOTE_DIR)) {
                state.blockListing.countDown(); awaitIgnoringInterrupts(state.releaseListing);
            }
            try (var children = Files.list(state.resolve(path))) {
                return children.map(child -> {
                    try {
                        boolean directory = Files.isDirectory(child);
                        return new FileMetadata(path.resolve(child.getFileName().toString()), directory,
                                directory ? -1 : Files.size(child), Files.getLastModifiedTime(child).toInstant());
                    } catch (IOException failure) { throw new UncheckedIOException(failure); }
                }).toList();
            } catch (IOException failure) { throw new StorageException("list failed", failure); }
        }
        @Override public void createDirectories(RemotePath path) throws StorageException {
            state.mutations++;
            try { Files.createDirectories(state.resolve(path)); }
            catch (IOException failure) { throw new StorageException("mkdir failed", failure); }
        }
        @Override public void delete(RemotePath path) throws StorageException {
            state.mutations++;
            try { Files.deleteIfExists(state.resolve(path)); }
            catch (IOException failure) { throw new StorageException("delete failed", failure); }
        }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            state.mutations++;
            try {
                if (overwrite) Files.move(state.resolve(source), state.resolve(target), StandardCopyOption.REPLACE_EXISTING);
                else Files.move(state.resolve(source), state.resolve(target));
            }
            catch (IOException failure) { throw new StorageException("move failed", failure); }
        }
        @Override public void close() throws StorageException {
            state.closes.incrementAndGet();
            if (state.failClose) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "close failed", null);
        }
    }
}
