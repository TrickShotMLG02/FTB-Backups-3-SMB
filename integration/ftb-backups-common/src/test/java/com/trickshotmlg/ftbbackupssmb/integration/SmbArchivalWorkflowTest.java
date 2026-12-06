package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
    void remoteOnlyStreamsVerifiedManagedZipWithoutCreatingAssignedLocalArchive() throws Exception {
        Path world = Files.createDirectories(temp.resolve("remote-only-source/world"));
        Path level = Files.writeString(world.resolve("level.dat"), "remote-only-level");
        Path extra = Files.writeString(temp.resolve("remote-only-extra.txt"), "preserve extra archive files");
        Path assignedLocal = temp.resolve("ftb-backups/remote-only.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-storage"));
        SmbAddonSettings settings = remoteOnlySettings(false, 0, true);
        List<String> progress = new ArrayList<>(), logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        long returnedSize = workflow.createArchive(assignedLocal,
                new MapBuilder().add(level, "world/level.dat").add(extra, "extra/data.txt").values(), 3, progress::add, logs::add);

        assertFalse(Files.exists(assignedLocal), "remote-only mode must not create a local ZIP");
        assertEquals(List.of("world/level.dat", "extra/data.txt"), progress);
        Path remote = storage.file("remote-only.zip");
        assertEquals(Files.size(remote), returnedSize);
        assertEquals(2, ZipArchives.validate(remote, com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults()).files());
        var record = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("remote-only.zip")).orElseThrow();
        assertEquals(returnedSize, record.size());
        assertEquals(new com.trickshotmlg.ftbbackupssmb.backup.BackupService(storage).sha256(RemotePath.of("remote-only.zip")), record.sha256());
        assertEquals(3, storage.closeCalls, "publication, ownership, and current managed verification use separately closed handles");
        assertTrue(storage.files().stream().noneMatch(name -> name.endsWith(".part")));
        assertTrue(logs.stream().anyMatch(line -> line.contains("delete_local_after_upload has no effect")));
    }

    @Test
    void remoteOnlyLimitViolationDoesNotPublishRegisterOwnershipOrRunRetention() throws Exception {
        LocalStorage storage=openLocalStorage(temp.resolve("remote-only-limit"));
        SmbAddonSettings settings=remoteOnlySettings(true,1,false);
        Path priorSource=Files.writeString(temp.resolve("limit-prior-source"),"prior intact");
        SmbArchivalWorkflow ordinary=workflow(()->settings,key->"test-password",config->storage);
        ordinary.createArchive(temp.resolve("prior-local/prior.zip"),new MapBuilder().add(priorSource,"world/data.txt").values(),5,null,null);
        byte[] priorBytes=Files.readAllBytes(storage.file("prior.zip"));
        var priorOwner=new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage,RemotePath.of(""),"remote-owner")
                .read(RemotePath.of("prior.zip")).orElseThrow();
        Path oversized=Files.write(temp.resolve("limit-oversized-source"),new byte[5]);
        SmbArchivalWorkflow limited=new SmbArchivalWorkflow(()->settings,key->"test-password",config->storage,()->null,
                ()->new ExtractionLimits(1,4,10));
        Path assigned=temp.resolve("limited-local/limited.zip");
        List<String> diagnostics=new ArrayList<>();
        IOException failure=assertThrows(IOException.class,()->limited.createArchive(assigned,
                new MapBuilder().add(oversized,"world/data.bin").values(),5,null,diagnostics::add));
        assertTrue(failure.getMessage().contains("entry uncompressed byte limit"));
        assertFalse(Files.exists(assigned));
        assertFalse(storage.exists(RemotePath.of("limited.zip")));
        assertArrayEquals(priorBytes,Files.readAllBytes(storage.file("prior.zip")));
        assertEquals(priorOwner,new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage,RemotePath.of(""),"remote-owner")
                .read(RemotePath.of("prior.zip")).orElseThrow());
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
        assertTrue(diagnostics.stream().noneMatch(line->line.contains("TEST_PASSWORD")));
    }

    @Test
    void localFirstLimitViolationFailsBeforeFinalizingOrPublishingTheManagedArchive() throws Exception {
        LocalStorage storage=openLocalStorage(temp.resolve("local-first-limit"));
        SmbAddonSettings settings=settings(true,VerificationPolicy.SHA256);
        Path oversized=Files.write(temp.resolve("local-first-oversized-source"),new byte[5]);
        SmbArchivalWorkflow limited=new SmbArchivalWorkflow(()->settings,key->"test-password",config->storage,()->null,
                ()->new ExtractionLimits(1,4,10));
        Path assigned=temp.resolve("local-limit/local.zip");
        IOException failure=assertThrows(IOException.class,()->limited.createArchive(assigned,
                new MapBuilder().add(oversized,"world/data.bin").values(),5,null,null));
        assertTrue(failure.getMessage().contains("entry uncompressed byte limit"));
        assertFalse(Files.exists(assigned));
        try(var entries=Files.list(assigned.getParent())){assertFalse(entries.anyMatch(path->path.getFileName().toString().endsWith(".part")));}
        assertTrue(storage.files().isEmpty());
    }

    @Test
    void remoteOnlyRetentionIsOptionalAndPrunesOnlyWhenEnabled() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-retention"));
        SmbAddonSettings settings = remoteOnlySettings(true, 1, false);
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);
        Path one = temp.resolve("ftb-one/one.zip"), two = temp.resolve("ftb-two/two.zip");
        Path sourceOne = Files.writeString(temp.resolve("remote-retention-one.txt"), "first remote backup");
        Path sourceTwo = Files.writeString(temp.resolve("remote-retention-two.txt"), "second remote backup");

        workflow.createArchive(one, new MapBuilder().add(sourceOne, "world/data.txt").values(), 4, null, null);
        workflow.createArchive(two, new MapBuilder().add(sourceTwo, "world/data.txt").values(), 4, null, null);

        assertFalse(Files.exists(one));
        assertFalse(Files.exists(two));
        assertFalse(storage.exists(RemotePath.of("one.zip")));
        assertTrue(storage.exists(RemotePath.of("two.zip")));
        var records = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner");
        assertTrue(records.read(RemotePath.of("one.zip")).isEmpty());
        assertTrue(records.read(RemotePath.of("two.zip")).isPresent());
    }

    @Test
    void remoteOnlyRejectsLocalObjectsAndInvalidConfigurationBeforeOpeningStorage() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-validation"));
        SmbArchivalWorkflow shouldNotOpen = workflow(() -> remoteOnlySettings(false, 0, true), key -> "password",
                config -> { throw new AssertionError("invalid or occupied paths must fail before SMB access"); });
        Path source = Files.writeString(temp.resolve("remote-only-validation-source.txt"), "source");
        Path existing = temp.resolve("existing/backup.zip");
        Files.createDirectories(existing.getParent());
        Files.writeString(existing, "pre-existing local archive");
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> shouldNotOpen.createArchive(existing,
                new MapBuilder().add(source, "data.txt").values(), 5, null, null));
        assertEquals("pre-existing local archive", Files.readString(existing));

        Path occupiedDirectory = temp.resolve("occupied-directory/backup.zip");
        Files.createDirectories(occupiedDirectory);
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> shouldNotOpen.createArchive(occupiedDirectory,
                new MapBuilder().add(source, "data.txt").values(), 5, null, null));
        assertTrue(Files.isDirectory(occupiedDirectory));

        Path dangling = temp.resolve("dangling/backup.zip");
        Files.createDirectories(dangling.getParent());
        try {
            Files.createSymbolicLink(dangling, temp.resolve("missing-target.zip"));
            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> shouldNotOpen.createArchive(dangling,
                    new MapBuilder().add(source, "data.txt").values(), 5, null, null));
        } catch (UnsupportedOperationException | SecurityException | IOException unavailable) {
            // This Windows/filesystem may not permit creating symbolic links in an unprivileged test process.
        }

        SmbAddonSettings badVerification = remoteOnlySettings(false, 0, true, VerificationPolicy.SIZE);
        SmbArchivalWorkflow invalid = workflow(() -> badVerification, key -> "password",
                config -> { throw new AssertionError("invalid remote-only verification must fail before SMB access"); });
        assertThrows(IllegalStateException.class, () -> invalid.createArchive(temp.resolve("no-remote.zip"),
                new MapBuilder().add(source, "data.txt").values(), 5, null, null));

        SmbAddonSettings noCredentials = new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "", "",
                5, 15, false, false, VerificationPolicy.SHA256, false, true, "remote-owner", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        SmbArchivalWorkflow missingCredentials = workflow(() -> noCredentials, key -> null,
                config -> { throw new AssertionError("missing credentials must fail before storage access"); });
        assertThrows(IllegalStateException.class, () -> missingCredentials.createArchive(temp.resolve("missing-credentials.zip"),
                new MapBuilder().add(source, "data.txt").values(), 5, null, null));
        assertFalse(Files.exists(temp.resolve("missing-credentials.zip")));
        assertTrue(storage.files().isEmpty());
    }

    @Test
    void remoteOnlyOwnershipFailureKeepsFinalRemoteArchiveAndNeverReturnsNominalSize() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-owner-failure"));
        storage.failOwnershipRegistration = true;
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("remote-owner-failure.txt"), "published before ownership failure");
        Path assignedLocal = temp.resolve("ftb-local/owner-failure.zip");

        IOException failure = assertThrows(IOException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "world/marker.txt").values(), 5, null, logs::add));

        assertFalse(Files.exists(assignedLocal));
        assertTrue(storage.exists(RemotePath.of("owner-failure.zip")), "finalized remote archive is preserved");
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("owner-failure.zip")).isEmpty());
        assertTrue(failure.getMessage().contains("ownership registration"));
        assertTrue(logs.stream().anyMatch(line -> line.contains("may remain without confirmed managed recovery eligibility")));
        assertFalse(String.join("\n", logs).contains("test-password"));
    }

    @Test
    void remoteOnlyPublicationCloseFailureWithholdsSuccessAndDoesNotRegisterOwnership() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-publication-close"));
        storage.failCloseOnCall = 1;
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("remote-close-source.txt"), "publication close is required");
        Path assignedLocal = temp.resolve("ftb-local/close-failure.zip");

        IOException failure = assertThrows(IOException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "world/data.txt").values(), 5, null, null));

        assertTrue(failure.getMessage().contains("archive publication"));
        assertFalse(Files.exists(assignedLocal));
        assertTrue(storage.exists(RemotePath.of("close-failure.zip")), "a finalized archive may remain after storage closure uncertainty");
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("close-failure.zip")).isEmpty());
    }

    @Test
    void remoteOnlyOwnershipCloseFailureWithholdsSuccessAndPreservesUncertainRecord() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-owner-close"));
        storage.failCloseOnCall = 2;
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("remote-owner-close-source.txt"), "owner close uncertain");
        Path assignedLocal = temp.resolve("ftb-local/owner-close.zip");

        assertThrows(IOException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "world/data.txt").values(), 5, null, null));

        assertFalse(Files.exists(assignedLocal));
        assertTrue(storage.exists(RemotePath.of("owner-close.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("owner-close.zip")).isPresent(), "a record moved before close failure is preserved");
    }

    @Test
    void remoteOnlyCurrentIntegrityFailureWithholdsSuccessAfterOwnershipRegistration() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-current-corruption"));
        storage.afterOwnershipMove = () -> {
            try {
                Path archive = storage.file("current-corruption.zip");
                byte[] bytes = Files.readAllBytes(archive); bytes[bytes.length - 1] ^= 1; Files.write(archive, bytes);
            } catch (IOException failure) { throw new RuntimeException(failure); }
        };
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("remote-current-corruption-source.txt"), "digest must remain valid");
        Path assignedLocal = temp.resolve("ftb-local/current-corruption.zip");

        assertThrows(IOException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "world/data.txt").values(), 5, null, null));

        assertFalse(Files.exists(assignedLocal));
        assertTrue(storage.exists(RemotePath.of("current-corruption.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("current-corruption.zip")).isPresent());
    }

    @Test
    void remoteOnlyOlderRetentionFailureMaySucceedButUncertainStorageClosureFails() throws Exception {
        LocalStorage olderFailureStorage = openLocalStorage(temp.resolve("remote-only-older-retention-failure"));
        SmbAddonSettings retention = remoteOnlySettings(true, 1, false);
        SmbArchivalWorkflow workflow = workflow(() -> retention, key -> "test-password", config -> olderFailureStorage);
        Path firstSource = Files.writeString(temp.resolve("retention-old-first.txt"), "older candidate");
        Path secondSource = Files.writeString(temp.resolve("retention-old-second.txt"), "current backup");
        Path first = temp.resolve("local-first/older.zip"), second = temp.resolve("local-second/current.zip");
        workflow.createArchive(first, new MapBuilder().add(firstSource, "data.txt").values(), 5, null, null);
        olderFailureStorage.failDeleteName = "older.zip";
        List<String> warning = new ArrayList<>();
        long returned = workflow.createArchive(second, new MapBuilder().add(secondSource, "data.txt").values(), 5, null, warning::add);
        assertTrue(returned > 0);
        assertTrue(olderFailureStorage.exists(RemotePath.of("older.zip")));
        assertTrue(olderFailureStorage.exists(RemotePath.of("current.zip")));
        assertTrue(warning.stream().anyMatch(line -> line.contains("retention failed on an older backup")));

        LocalStorage uncertain = openLocalStorage(temp.resolve("remote-only-retention-close-failure"));
        SmbArchivalWorkflow uncertainWorkflow = workflow(() -> retention, key -> "test-password", config -> uncertain);
        Path oldSource = Files.writeString(temp.resolve("retention-uncertain-old.txt"), "old remains");
        Path currentSource = Files.writeString(temp.resolve("retention-uncertain-current.txt"), "new current");
        uncertainWorkflow.createArchive(temp.resolve("uncertain-local/old.zip"), new MapBuilder().add(oldSource, "data.txt").values(), 5, null, null);
        uncertain.failDeleteName = "old.zip";
        uncertain.failCloseOnCall = 6;
        Path currentLocal = temp.resolve("uncertain-local/new.zip");
        assertThrows(IOException.class, () -> uncertainWorkflow.createArchive(currentLocal,
                new MapBuilder().add(currentSource, "data.txt").values(), 5, null, null));
        assertFalse(Files.exists(currentLocal));
        assertTrue(uncertain.exists(RemotePath.of("new.zip")));
        assertTrue(uncertain.exists(RemotePath.of("old.zip")));
    }

    @Test
    void remoteOnlySourceFailureAndRemoteCollisionDoNotReturnSuccessOrReplaceExistingArchive() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-source-and-collision"));
        Path existing = storage.file("occupied.zip"); Files.writeString(existing, "pre-existing remote bytes");
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("remote-only-collision-source.txt"), "new source");
        Path assignedLocal = temp.resolve("ftb-local/occupied.zip");
        IOException collision = assertThrows(IOException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "data.txt").values(), 5, null, null));
        assertFalse(collision.getMessage().contains("test-password"));
        assertArrayEquals("pre-existing remote bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8), Files.readAllBytes(existing));
        assertFalse(Files.exists(assignedLocal));

        Path missing = temp.resolve("source-does-not-exist");
        Path anotherLocal = temp.resolve("ftb-local/source-failure.zip");
        assertThrows(IOException.class, () -> workflow.createArchive(anotherLocal,
                new MapBuilder().add(missing, "data.txt").values(), 5, null, null));
        assertFalse(storage.exists(RemotePath.of("source-failure.zip")));
        assertFalse(Files.exists(anotherLocal));
        assertTrue(storage.files().stream().noneMatch(name -> name.endsWith(".part")));
    }

    @Test
    void remoteOnlyFailsIfLocalArchiveAppearsDuringPublicationAndPreservesBothObjects() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("remote-only-local-race"));
        Path assignedLocal = temp.resolve("ftb-local/raced.zip");
        storage.afterMove = () -> {
            try { Files.createDirectories(assignedLocal.getParent()); Files.writeString(assignedLocal, "external object"); }
            catch (IOException failure) { throw new RuntimeException(failure); }
        };
        SmbArchivalWorkflow workflow = workflow(() -> remoteOnlySettings(false, 0, false), key -> "test-password", config -> storage);
        Path source = Files.writeString(temp.resolve("local-race-source.txt"), "remote archive remains");

        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> workflow.createArchive(assignedLocal,
                new MapBuilder().add(source, "world/data.txt").values(), 5, null, null));

        assertEquals("external object", Files.readString(assignedLocal));
        assertTrue(storage.exists(RemotePath.of("raced.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "remote-owner")
                .read(RemotePath.of("raced.zip")).isPresent());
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
        assertEquals(9, storage.closeCalls, "publication, ownership registration, and retention own separate storage handles");
    }

    @Test
    void independentOwnershipKeepsMultipleManagedBackupsWhenRetentionIsDisabled() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("independent-ownership-remote"));
        SmbAddonSettings settings = ownershipSettings(false, "survival", false, "", 0);
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);
        Path firstSource = Files.writeString(temp.resolve("independent-first.txt"), "first managed archive");
        Path secondSource = Files.writeString(temp.resolve("independent-second.txt"), "second managed archive");
        Path first = temp.resolve("independent-backups/first.zip");
        Path second = temp.resolve("independent-backups/second.zip");

        workflow.createArchive(first, new MapBuilder().add(firstSource, "world/data.txt").values(), 5, null, null);
        workflow.createArchive(second, new MapBuilder().add(secondSource, "world/data.txt").values(), 5, null, null);

        assertTrue(storage.exists(RemotePath.of("first.zip")));
        assertTrue(storage.exists(RemotePath.of("second.zip")), "disabled retention must not prune older managed backups");
        var records = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival").list();
        assertEquals(2, records.size());
        assertTrue(records.stream().allMatch(record -> record.ownerId().equals("survival")));
        var inventory = new com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventory(storage).scan(RemotePath.of(""));
        assertTrue(inventory.complete());
        assertEquals(2, inventory.entries().size());
        var verifier = new com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerifier(storage);
        for (var entry : inventory.entries()) {
            assertEquals(com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupVerificationResult.Status.VERIFIED,
                    verifier.verify(RemotePath.of(""), entry).status());
        }
    }

    @Test
    void ownershipRegistrationFailurePreservesLocalAndPublishedRemoteArchives() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("ownership-failure-remote"));
        storage.failOwnershipRegistration = true;
        SmbAddonSettings settings = deletionWithRetentionSettings("workflow-test", 5);
        Path source = Files.writeString(temp.resolve("ownership-failure-source.txt"), "verified remote data");
        Path archive = temp.resolve("ownership-failure-backups/managed.zip");
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        long reportedSize = workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "local fallback is required when ownership registration fails");
        assertTrue(storage.exists(RemotePath.of("managed.zip")), "successful remote publication is retained");
        assertEquals(Files.size(storage.file("managed.zip")), reportedSize);
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test")
                .list().isEmpty(), "failed ownership registration must not report or leave a record");
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership registration failed")));
        assertFalse(logs.stream().anyMatch(line -> line.contains("ownership registration succeeded")));
        assertFalse(String.join("\n", logs).contains("test-password"), "credential-bearing storage errors must not reach logs");
        assertFalse(storage.files().stream().anyMatch(name -> name.endsWith(".part")));
    }

    @Test
    void invalidRequiredOwnershipConfigurationPreservesLocalArchive() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("invalid-owner-config-remote"));
        SmbAddonSettings settings = deletionWithRetentionSettings("", 5);
        Path source = Files.writeString(temp.resolve("invalid-owner-source.txt"), "verified remote data");
        Path archive = temp.resolve("invalid-owner-backups/managed.zip");
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, null);

        assertTrue(Files.isRegularFile(archive), "required ownership metadata was not validly registered");
        assertTrue(storage.exists(RemotePath.of("managed.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "fallback-owner")
                .list().isEmpty());
    }

    @Test
    void uncertainOwnershipStorageClosePreservesLocalArchive() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("uncertain-owner-close-remote"));
        storage.failCloseOnCall = 2; // The publication connection closes first; ownership closes second.
        SmbAddonSettings settings = deletionWithRetentionSettings("workflow-test", 5);
        Path source = Files.writeString(temp.resolve("uncertain-owner-close-source.txt"), "verified remote data");
        Path archive = temp.resolve("uncertain-owner-close-backups/managed.zip");
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "a failed close leaves registration outcome uncertain");
        assertTrue(storage.exists(RemotePath.of("managed.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test")
                .read(RemotePath.of("managed.zip")).isPresent(), "the record may have been committed before the failed close");
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership registration failed or could not be confirmed")));
        assertFalse(String.join("\n", logs).contains("test-password"));
        // The metadata may have reached SMB before the close failed, so it must not be interpreted as a confirmed outcome.
    }

    @Test
    void retentionFailureOnOlderCandidateKeepsCurrentRemoteAndAllowsConfiguredLocalCleanup() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("older-retention-failure-remote"));
        Path source = Files.writeString(temp.resolve("older-retention-source.txt"), "older backup");
        Path newerSource = Files.writeString(temp.resolve("newer-retention-source.txt"), "new current backup");
        Path oldLocal = temp.resolve("older-retention-backups/older.zip");
        SmbArchivalWorkflow initialWorkflow = workflow(
                () -> deletionWithRetentionSettings("workflow-test", 5), key -> "test-password", config -> storage);
        initialWorkflow.createArchive(oldLocal, new MapBuilder().add(source, "world/data.txt").values(), 5, null, null);

        storage.failDeleteName = "older.zip";
        Path currentLocal = temp.resolve("older-retention-backups/current.zip");
        SmbAddonSettings oneBackupPolicy = deletionWithRetentionSettings("workflow-test", 1);
        SmbArchivalWorkflow currentWorkflow = workflow(() -> oneBackupPolicy, key -> "test-password", config -> storage);

        currentWorkflow.createArchive(currentLocal, new MapBuilder().add(newerSource, "world/data.txt").values(), 5, null, null);

        assertTrue(storage.exists(RemotePath.of("current.zip")), "retention failure must not delete the new remote archive");
        assertTrue(storage.exists(RemotePath.of("older.zip")), "failed deletion leaves the older remote archive intact");
        assertFalse(Files.exists(currentLocal), "retention failure is isolated to an older candidate after current integrity was confirmed");
        var records = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test").list();
        assertEquals(2, records.size(), "both ownership records remain when older archive cleanup fails");
    }

    @Test
    void retentionCandidateFailureWithStorageCloseFailurePreservesCurrentLocalArchive() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("older-retention-close-failure-remote"));
        Path olderSource = Files.writeString(temp.resolve("older-retention-close-source.txt"), "older backup");
        Path currentSource = Files.writeString(temp.resolve("current-retention-close-source.txt"), "current backup");
        SmbArchivalWorkflow initialWorkflow = workflow(
                () -> deletionWithRetentionSettings("workflow-test", 5), key -> "test-password", config -> storage);
        initialWorkflow.createArchive(temp.resolve("retention-close-backups/older.zip"),
                new MapBuilder().add(olderSource, "world/data.txt").values(), 5, null, null);

        storage.failDeleteName = "older.zip";
        storage.failCloseOnCall = 6; // Current publication #4, ownership #5, retention #6.
        Path currentLocal = temp.resolve("retention-close-backups/current.zip");
        SmbAddonSettings oneBackupPolicy = deletionWithRetentionSettings("workflow-test", 1);
        SmbArchivalWorkflow currentWorkflow = workflow(() -> oneBackupPolicy, key -> "test-password", config -> storage);

        currentWorkflow.createArchive(currentLocal, new MapBuilder().add(currentSource, "world/data.txt").values(), 5, null, null);

        assertTrue(Files.isRegularFile(currentLocal), "suppressed storage closure failure makes current safety uncertain");
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(storage.exists(RemotePath.of("older.zip")));
    }

    @Test
    void retentionDisabledWithoutOwnershipKeepsLocalFallbackForUnmanagedPublication() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("retention-disabled-remote"));
        Path source = Files.writeString(temp.resolve("retention-disabled-source.txt"), "legacy behavior");
        Path archive = temp.resolve("retention-disabled-backups/unmanaged.zip");
        SmbAddonSettings settings = settings(true, VerificationPolicy.SHA256);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        long result = workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "unmanaged remote publication must not remove the local recovery copy");
        assertTrue(storage.exists(RemotePath.of("unmanaged.zip")));
        assertEquals(Files.size(storage.file("unmanaged.zip")), result);
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test")
                .list().isEmpty(), "ownership remains intentionally disabled with retention");
        assertTrue(logs.stream().anyMatch(line -> line.contains("enable ownership.enabled")));
    }

    @Test
    void currentRemoteIntegrityFailureAfterOwnershipRegistrationPreservesLocalArchive() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("current-integrity-retention-remote"));
        storage.afterOwnershipMove = () -> {
            try {
                byte[] bytes = Files.readAllBytes(storage.file("current.zip"));
                bytes[bytes.length / 2] ^= 1;
                Files.write(storage.file("current.zip"), bytes);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        };
        Path source = Files.writeString(temp.resolve("current-integrity-source.txt"), "verified before mutation");
        Path archive = temp.resolve("current-integrity-backups/current.zip");
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> deletionWithRetentionSettings("workflow-test", 5),
                key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "current archive integrity failure must preserve local fallback");
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test")
                .read(RemotePath.of("current.zip")).isPresent(), "ownership registration is preserved even if later integrity checking fails");
        assertTrue(logs.stream().anyMatch(line -> line.contains("current remote backup integrity")));
    }

    @Test
    void localDeletionDisabledPreservesArchiveAfterConfirmedRegistration() throws Exception {
        LocalStorage storage = openLocalStorage(temp.resolve("delete-disabled-remote"));
        Path source = Files.writeString(temp.resolve("delete-disabled-source.txt"), "keep local");
        Path archive = temp.resolve("delete-disabled-backups/managed.zip");
        SmbAddonSettings settings = new SmbAddonSettings("server", 445, "share", "backups", "", "backup",
                "TEST_PASSWORD", "", 5, 15, false, false, VerificationPolicy.SHA256, false,
                true, "workflow-test", 5, 0, 0);
        workflow(() -> settings, key -> "test-password", config -> storage)
                .createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, null);

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("managed.zip")));
        assertEquals(1, new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "workflow-test").list().size());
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
        assertTrue(Files.isRegularFile(archive), "local restore borrows and preserves the indexed archive");
        assertEquals(List.of("world/source.txt"), progress);
    }

    @Test
    void corruptExistingLocalArchiveDoesNotTriggerRemoteFallback() throws Exception {
        Path corrupt = Files.write(temp.resolve("corrupt-local-backup.zip"), new byte[]{1, 2, 3});
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(
                () -> { throw new AssertionError("local archive rejection must not read SMB settings"); },
                name -> { throw new AssertionError("local archive rejection must not resolve credentials"); },
                configuration -> { throw new AssertionError("local archive rejection must not open SMB"); });

        RestoreArchivePreparer.PreparationException failure = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> workflow.restoreArchive(corrupt, temp.resolve("corrupt-local-destination"), null));

        assertEquals(RestoreArchivePreparer.Reason.INVALID_LOCAL_ARCHIVE, failure.reason());
        assertFalse(Files.exists(temp.resolve("corrupt-local-destination")));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(corrupt));
    }

    @Test
    void restoresMissingLocalArchiveFromVerifiedRemoteCopyWithOverlayProgressAndCleanup() throws Exception {
        Path source = Files.writeString(temp.resolve("remote-restore-source.txt"), "remote restored world");
        Path archive = temp.resolve("backups/remote-restore.zip");
        Path remoteRoot = temp.resolve("remote-restore-storage");
        LocalStorage storage = openLocalStorage(remoteRoot);
        SmbAddonSettings settings = remoteRestoreSettings();
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, key -> "restore-password", config -> storage);
        workflow.createArchive(archive, new MapBuilder().add(source, "world/marker.txt").values(), 5, null, null);
        assertFalse(Files.exists(archive), "the setup simulates delete_local_after_upload");
        var records = new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage,
                RemotePath.of(""), "workflow-test").list();
        assertEquals(1, records.size());
        SmbArchivalWorkflow restoreWorkflow = new SmbArchivalWorkflow(() -> settings(), key -> "restore-password", config -> storage);

        Path destination = Files.createDirectories(temp.resolve("remote-restore-destination"));
        Files.writeString(destination.resolve("unrelated.txt"), "preserve this overlay file");
        List<String> progress = new ArrayList<>();
        int closesBeforeRestore = storage.closeCalls;

        restoreWorkflow.restoreArchive(archive, destination, file -> {
            assertEquals(closesBeforeRestore + 1, storage.closeCalls, "SMB storage is closed before extraction begins");
            progress.add(file);
        });

        assertEquals("remote restored world", Files.readString(destination.resolve("world/marker.txt")));
        assertEquals("preserve this overlay file", Files.readString(destination.resolve("unrelated.txt")));
        assertEquals(List.of("world/marker.txt"), progress);
        assertFalse(Files.exists(archive), "remote fallback does not recreate the indexed local archive");
        Path staging = archive.getParent().resolve(".ftbbackupssmb-restore-staging");
        try (var entries = Files.list(staging)) { assertEquals(0, entries.count(), "prepared archive staging is cleaned"); }
        assertEquals(records, new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage,
                RemotePath.of(""), "workflow-test").list());

        assertThrows(IOException.class, () -> restoreWorkflow.restoreArchive(archive, staging, null),
                "the operation staging root cannot also be an extraction destination");
        try (var entries = Files.list(staging)) { assertEquals(0, entries.count(), "overlap rejection cleans the prepared copy"); }
    }

    @Test
    void remoteRestorationAllowsTheFtbGameDirectoryContainingPrivateStaging() throws Exception {
        Path gameDirectory = Files.createDirectory(temp.resolve("ftb-game-directory"));
        Path worldFile = Files.writeString(Files.createDirectories(gameDirectory.resolve("recovery_world")).resolve("level.dat"),
                "modified level data");
        Path archivedWorldFile = Files.writeString(temp.resolve("archived-level.dat"), "restored level data");
        Path archive = gameDirectory.resolve("ftbbackups3/recovery.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("game-directory-restore-storage"));
        SmbAddonSettings settings = remoteRestoreSettings();
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, key -> "restore-password", config -> storage);
        workflow.createArchive(archive,
                new MapBuilder().add(archivedWorldFile, "recovery_world/level.dat").values(), 5, null, null);
        assertFalse(Files.exists(archive), "the setup simulates delete_local_after_upload");

        workflow.restoreArchive(archive, gameDirectory, null);

        assertEquals("restored level data", Files.readString(worldFile));
        assertFalse(Files.exists(archive), "restoration must not recreate the indexed local archive");
        Path staging = archive.getParent().resolve(".ftbbackupssmb-restore-staging");
        try (var entries = Files.list(staging)) {
            assertEquals(0, entries.count(), "the private operation directory is cleaned after restoring to the game directory");
        }
    }

    @Test
    void preparationFailuresDoNotTouchTheRestorationDestination() throws Exception {
        Path source = Files.writeString(temp.resolve("remote-failure-source.txt"), "trusted bytes");
        Path archive = temp.resolve("backups/remote-failure.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("remote-failure-storage"));
        SmbAddonSettings settings = remoteRestoreSettings();
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, key -> "restore-password", config -> storage);
        workflow.createArchive(archive, new MapBuilder().add(source, "world/marker.txt").values(), 5, null, null);

        Path destination = Files.createDirectories(temp.resolve("failed-restore-destination"));
        Files.writeString(destination.resolve("sentinel.txt"), "untouched");
        byte[] replacement = Files.readAllBytes(storage.file("remote-failure.zip"));
        replacement[replacement.length / 2] ^= 1;
        Files.write(storage.file("remote-failure.zip"), replacement);

        RestoreArchivePreparer.PreparationException failure = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> workflow.restoreArchive(archive, destination, null));
        assertEquals(RestoreArchivePreparer.Reason.INTEGRITY_FAILURE, failure.reason());
        assertEquals("untouched", Files.readString(destination.resolve("sentinel.txt")));
        try (var entries = Files.list(destination)) {
            assertEquals(1, entries.count(), "preparation failure occurs before extraction writes");
        }
        Path staging = archive.getParent().resolve(".ftbbackupssmb-restore-staging");
        try (var entries = Files.list(staging)) { assertEquals(0, entries.count()); }
    }

    @Test
    void extractionFailureCleansPreparedArchiveAndKeepsOriginalFailure() throws Exception {
        Path source = Files.writeString(temp.resolve("extract-failure-source.txt"), "extract me");
        Path archive = temp.resolve("backups/extract-failure.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("extract-failure-storage"));
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> remoteRestoreSettings(), key -> "restore-password", config -> storage);
        workflow.createArchive(archive, new MapBuilder().add(source, "world/marker.txt").values(), 5, null, null);
        Path destination = Files.createDirectory(temp.resolve("extract-failure-destination"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> workflow.restoreArchive(archive, destination, name -> { throw new IllegalStateException("progress failed"); }));

        assertEquals("progress failed", failure.getMessage());
        assertTrue(Files.exists(destination.resolve("world/marker.txt")), "extraction retains its established overlay semantics");
        Path staging = archive.getParent().resolve(".ftbbackupssmb-restore-staging");
        try (var entries = Files.list(staging)) { assertEquals(0, entries.count(), "prepared archive is cleaned after extraction failure"); }
    }

    @Test
    void missingOrUnmanagedRemoteArchiveFailsWithoutExtraction() throws Exception {
        Path destination = Files.createDirectories(temp.resolve("unmanaged-restore-destination"));
        Files.writeString(destination.resolve("sentinel.txt"), "keep");
        LocalStorage storage = openLocalStorage(temp.resolve("unmanaged-restore-storage"));
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> remoteRestoreSettings(), key -> "restore-password", config -> storage);
        Path missing = temp.resolve("backups/missing-remote.zip");
        RestoreArchivePreparer.PreparationException missingFailure = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> workflow.restoreArchive(missing, destination, null));
        assertEquals(RestoreArchivePreparer.Reason.REMOTE_ARCHIVE_MISSING, missingFailure.reason());

        Files.write(storage.file("unmanaged-remote.zip"), Files.readAllBytes(createZip("untrusted", temp.resolve("unmanaged-fixture.zip"))));
        RestoreArchivePreparer.PreparationException unmanagedFailure = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> workflow.restoreArchive(temp.resolve("backups/unmanaged-remote.zip"), destination, null));
        assertEquals(RestoreArchivePreparer.Reason.UNMANAGED_ARCHIVE, unmanagedFailure.reason());
        assertEquals("keep", Files.readString(destination.resolve("sentinel.txt")));
        try (var entries = Files.list(destination)) { assertEquals(1, entries.count()); }
    }

    @Test
    void simultaneousRestorationsToTheSameDestinationAreSerialized() throws Exception {
        Path payload = Files.writeString(temp.resolve("serialized-restore-source.txt"), "same destination");
        Path archive = temp.resolve("serialized-restore.zip");
        ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(payload, "world/marker.txt"))), archive, 5, null);
        Path destination = Files.createDirectory(temp.resolve("serialized-restore-destination"));
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(
                () -> { throw new AssertionError("local restoration must not consult SMB"); },
                name -> { throw new AssertionError("local restoration must not resolve credentials"); },
                configuration -> { throw new AssertionError("local restoration must not connect"); });
        CountDownLatch firstEntry = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1), secondEntry = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                workflow.restoreArchive(archive, destination, file -> {
                    firstEntry.countDown();
                    try { assertTrue(releaseFirst.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new RuntimeException(interrupted); }
                });
            } catch (Throwable problem) { failure.compareAndSet(null, problem); }
        }, "restore-first-test");
        first.start();
        assertTrue(firstEntry.await(5, TimeUnit.SECONDS));

        Thread second = new Thread(() -> {
            secondStarted.countDown();
            try { workflow.restoreArchive(archive, destination, file -> secondEntry.countDown()); }
            catch (Throwable problem) { failure.compareAndSet(null, problem); }
        }, "restore-second-test");
        second.start();
        assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (second.getState() != Thread.State.WAITING && System.nanoTime() < deadline) Thread.onSpinWait();
        assertEquals(Thread.State.WAITING, second.getState(), "the second restore waits on the per-destination lock");
        assertEquals(1, secondEntry.getCount(), "the second extraction has not started");

        releaseFirst.countDown();
        first.join(TimeUnit.SECONDS.toMillis(5));
        second.join(TimeUnit.SECONDS.toMillis(5));
        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertNull(failure.get());
        assertEquals(0, secondEntry.getCount());
        assertEquals("same destination", Files.readString(destination.resolve("world/marker.txt")));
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
        SmbArchivalWorkflow workflow = workflow(() -> ownershipSettings(true, "workflow-test", false, "", 0), key -> "password", config -> storage);

        long result = workflow.createArchive(archive, new MapBuilder().add(source, "source.txt").values(), 5, null, null);

        assertFalse(Files.exists(archive));
        assertEquals(3, storage.closeCalls, "publication, ownership registration, and current-archive verification use separately closed handles");
        assertTrue(storage.exists(RemotePath.of("delete.zip")));
        assertEquals(Files.size(storage.file("delete.zip")), result);
    }

    @Test
    void independentOwnershipAllowsSafeLocalDeletionWithoutRetention() throws Exception {
        Path source = Files.writeString(temp.resolve("independent-delete-source.txt"), "managed before local cleanup");
        Path archive = temp.resolve("independent-delete-backups/managed.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("independent-delete-remote"));
        SmbAddonSettings settings = ownershipSettings(true, "survival", false, "", 5);
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, null);

        assertFalse(Files.exists(archive));
        assertTrue(storage.exists(RemotePath.of("managed.zip")));
        assertEquals(1, new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival")
                .list().size());
    }

    @Test
    void unownedRemotePublicationDoesNotDeleteLocalFallbackAndExplainsWhy() throws Exception {
        Path source = Files.writeString(temp.resolve("unmanaged-delete-source.txt"), "retain local recovery copy");
        Path archive = temp.resolve("unmanaged-delete-backups/unmanaged.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("unmanaged-delete-remote"));
        SmbAddonSettings settings = new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, true);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("unmanaged.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival")
                .list().isEmpty());
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership.enabled") && line.contains("without enabling remote retention")));
        assertFalse(String.join("\n", logs).contains("test-password"));
    }

    @Test
    void invalidEnabledRetentionPreservesLocalArchiveAfterIndependentOwnershipRegistration() throws Exception {
        Path source = Files.writeString(temp.resolve("invalid-retention-source.txt"), "registered but not pruned");
        Path archive = temp.resolve("invalid-retention-backups/current.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("invalid-retention-remote"));
        SmbAddonSettings settings = new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, true, true, "survival", true, "SURVIVAL", 0, 0, 0);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "invalid active retention policy must preserve local fallback");
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertEquals("survival", new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival")
                .read(RemotePath.of("current.zip")).orElseThrow().ownerId());
        assertTrue(logs.stream().anyMatch(line -> line.contains("retention configuration is invalid")));
    }

    @Test
    void independentOwnershipRechecksCurrentDigestBeforeDeletingLocalFallback() throws Exception {
        Path source = Files.writeString(temp.resolve("ownership-only-integrity-source.txt"), "verified at publication");
        Path archive = temp.resolve("ownership-only-integrity-backups/current.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("ownership-only-integrity-remote"));
        storage.afterOwnershipMove = () -> {
            try {
                Path remote = storage.file("current.zip");
                byte[] bytes = Files.readAllBytes(remote);
                bytes[bytes.length / 2] ^= 1;
                Files.write(remote, bytes);
            } catch (IOException failure) {
                throw new RuntimeException(failure);
            }
        };
        SmbAddonSettings settings = ownershipSettings(true, "survival", false, "", 0);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "post-registration digest mismatch must preserve the local fallback");
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival")
                .read(RemotePath.of("current.zip")).isPresent());
        assertTrue(logs.stream().anyMatch(line -> line.contains("current archive integrity could not be reconfirmed")));
    }

    @Test
    void independentOwnershipVerificationStorageCloseFailurePreservesLocalFallback() throws Exception {
        Path source = Files.writeString(temp.resolve("ownership-only-close-source.txt"), "verified managed archive");
        Path archive = temp.resolve("ownership-only-close-backups/current.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("ownership-only-close-remote"));
        storage.failCloseOnCall = 3; // Publication, ownership registration, then current-archive verification.
        SmbAddonSettings settings = ownershipSettings(true, "survival", false, "", 0);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "verification storage closure must succeed before local deletion");
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(logs.stream().anyMatch(line -> line.contains("current archive integrity could not be reconfirmed")));
    }

    @Test
    void ownershipRegistrationWithoutSha256IsSkippedAndLocalArchiveRemains() throws Exception {
        Path source = Files.writeString(temp.resolve("ownership-size-only-source.txt"), "not eligible for managed ownership");
        Path archive = temp.resolve("ownership-size-only-backups/current.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("ownership-size-only-remote"));
        SmbAddonSettings settings = new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SIZE, true, true, "survival", false, "", 0, 0, 0);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings, key -> "test-password", config -> storage);

        workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("current.zip")));
        assertTrue(new com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore(storage, RemotePath.of(""), "survival")
                .list().isEmpty());
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership registration was not attempted")
                && line.contains("IllegalStateException")));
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
        assertTrue(logs.stream().anyMatch(message -> message.contains("current archive integrity could not be confirmed")));
    }

    @Test
    void failedPublicationRetainsLocalArchiveWhenDeletionIsEnabled() throws Exception {
        Path source = Files.writeString(temp.resolve("source-fail-delete.txt"), "retain");
        Path archive = temp.resolve("backups/failed-delete.zip");
        LocalStorage storage = new LocalStorage(temp.resolve("remote-fail-delete"));
        storage.failMove = true;
        SmbArchivalWorkflow workflow = workflow(() -> ownershipSettings(true, "workflow-test", false, "", 0), key -> "password", config -> storage);

        assertThrows(IOException.class, () -> workflow.createArchive(archive,
                new MapBuilder().add(source, "source.txt").values(), 5, null, null));

        assertTrue(Files.isRegularFile(archive));
        assertFalse(storage.files().stream().anyMatch(name -> name.endsWith(".part")));
    }

    @Test
    void sizeOnlyUnmanagedPublicationKeepsLocalArchiveDespiteDeletionRequest() throws Exception {
        Path source = Files.writeString(temp.resolve("size-only-unmanaged-source.txt"), "publication can use configured size verification");
        Path archive = temp.resolve("backups/size-only-unmanaged.zip");
        LocalStorage storage = openLocalStorage(temp.resolve("size-only-unmanaged-remote"));
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = workflow(() -> settings(true, VerificationPolicy.SIZE), key -> "password", config -> storage);

        long result = workflow.createArchive(archive, new MapBuilder().add(source, "world/data.txt").values(), 5, null, logs::add);

        assertTrue(Files.isRegularFile(archive));
        assertTrue(storage.exists(RemotePath.of("size-only-unmanaged.zip")));
        assertEquals(Files.size(storage.file("size-only-unmanaged.zip")), result);
        assertTrue(logs.stream().anyMatch(line -> line.contains("enable ownership.enabled")));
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
        SmbArchivalWorkflow workflow = workflow(() -> ownershipSettings(true, "workflow-test", false, "", 0), key -> "password", config -> storage);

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
                5, 15, false, false, VerificationPolicy.SHA256, false, true, "Workflow-Test",
                true, "workflow-test", 2, 0, 0);
    }

    private static SmbAddonSettings remoteRestoreSettings() {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, true, true, "workflow-test", 5, 0, 0);
    }

    private static SmbAddonSettings deletionWithRetentionSettings(String owner, int maxBackups) {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, true, true, owner, maxBackups, 0, 0);
    }

    private static SmbAddonSettings ownershipSettings(boolean deleteLocal, String owner, boolean retentionEnabled,
                                                       String legacyOwner, int maxBackups) {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, VerificationPolicy.SHA256, deleteLocal, true, owner,
                retentionEnabled, legacyOwner, maxBackups, 0, 0);
    }

    private static SmbAddonSettings remoteOnlySettings(boolean retentionEnabled, int maxBackups, boolean deleteLocal) {
        return remoteOnlySettings(retentionEnabled, maxBackups, deleteLocal, VerificationPolicy.SHA256);
    }

    private static SmbAddonSettings remoteOnlySettings(boolean retentionEnabled, int maxBackups, boolean deleteLocal,
            VerificationPolicy verification) {
        return new SmbAddonSettings("server", 445, "share", "backups", "", "backup", "TEST_PASSWORD", "",
                5, 15, false, false, verification, deleteLocal, true, "remote-owner", retentionEnabled, "",
                maxBackups, 0, 0, BackupCreationMode.REMOTE_ONLY);
    }

    private static Path createZip(String contents, Path archive) throws IOException {
        try (var output = Files.newOutputStream(archive);
             var zip = new java.util.zip.ZipOutputStream(output)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("marker.txt"));
            zip.write(contents.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return archive;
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
        private int failCloseOnCall;
        private boolean failOwnershipRegistration;
        private String failDeleteName;
        private Runnable afterOwnershipMove;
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
            if (failOwnershipRegistration && path.toString().contains(".ftbbackupssmb")) {
                throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "controlled ownership write failure test-password", null);
            }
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
            if (path.toString().equals(failDeleteName))
                throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "controlled delete failed with test-password", null);
            try { Files.deleteIfExists(resolve(path)); } catch (IOException e) { throw new StorageException("delete failed", e); }
        }
        @Override public void move(RemotePath source, RemotePath target) throws StorageException { move(source, target, false); }
        @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException {
            if (failMove) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "move failed", null);
            try {
                Files.move(resolve(source), resolve(target), overwrite ? new StandardCopyOption[]{StandardCopyOption.REPLACE_EXISTING} : new StandardCopyOption[]{});
                if (failAfterMove) throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "connection lost after move", null);
                if (afterOwnershipMove != null && target.toString().contains(".ftbbackupssmb")) afterOwnershipMove.run();
                if (afterMove != null) afterMove.run();
            } catch (StorageException e) { throw e; }
            catch (IOException e) { throw new StorageException("move failed", e); }
        }
        @Override public void close() throws StorageException {
            closeCalls++;
            if (failClose || (failCloseOnCall > 0 && closeCalls == failCloseOnCall))
                throw new StorageException(StorageException.Kind.CONNECTION_FAILED, "close failed", null);
        }
    }
}
