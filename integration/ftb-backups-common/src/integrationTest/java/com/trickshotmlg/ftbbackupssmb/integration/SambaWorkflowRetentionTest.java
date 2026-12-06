package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.*;
import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.archival.ZipArchives;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises the production shared FTB workflow and retention against an isolated Samba share. */
class SambaWorkflowRetentionTest {
    private static final String USER="backup_test", PASSWORD="workflow-retention-test", SHARE="backups";
    @SuppressWarnings("resource")
    private static final GenericContainer<?> SAMBA = new GenericContainer<>(DockerImageName.parse("ghcr.io/dockur/samba:4.23.10@sha256:d8d025664cf6c39bc727309830b71475fdff83499e1eb75f16849cf2c5526cb3"))
            .withExposedPorts(445).withEnv("NAME", SHARE).withEnv("USER", USER).withEnv("PASS", PASSWORD);
    @TempDir Path temp;
    @BeforeAll static void start() { SAMBA.start(); }
    @AfterAll static void stop() { SAMBA.stop(); }

    @Test void sharedWorkflowRegistersPrunesAndRestoresSurvivingBackup() throws Exception {
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, "shared-workflow", "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "workflow", 2, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path firstSource=Files.writeString(temp.resolve("one.txt"),"backup one");
        Path secondSource=Files.writeString(temp.resolve("two.txt"),"backup two");
        Path thirdSource=Files.writeString(temp.resolve("three.txt"),"backup three");
        Path local=temp.resolve("backups");Files.createDirectories(local);
        Path one=local.resolve("one.zip"),two=local.resolve("two.zip"),three=local.resolve("three.zip");
        workflow.createArchive(one, Map.of(firstSource,"world/data.txt"),6,null,null);
        workflow.createArchive(two, Map.of(secondSource,"world/data.txt"),6,null,null);
        workflow.createArchive(three, Map.of(thirdSource,"world/data.txt"),6,null,null);
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertFalse(storage.exists(RemotePath.of("one.zip")));
            assertTrue(storage.exists(RemotePath.of("two.zip")));
            assertTrue(storage.exists(RemotePath.of("three.zip")));
            var records = new BackupOwnershipStore(storage,RemotePath.of(""),"workflow");
            assertTrue(records.read(RemotePath.of("one.zip")).isEmpty());
            ManagedBackup survivor=records.read(RemotePath.of("two.zip")).orElseThrow();
            Path restored=temp.resolve("restored");
            new BackupService(storage).restore(survivor.archive(),restored,
                    new RestoreOptions(false,com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults(),temp,survivor.size(),survivor.sha256()),null);
            assertEquals("backup two",Files.readString(restored.resolve("world/data.txt")));
        }
        assertTrue(Files.exists(one)); assertTrue(Files.exists(two)); assertTrue(Files.exists(three));
    }

    @Test void retentionAndLocalDeletionCanBeEnabledTogether() throws Exception {
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, "shared-delete", "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true, true, "delete-test", 5, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path source=Files.writeString(temp.resolve("delete-source.txt"),"delete only after publication");
        Path local=temp.resolve("delete-backup.zip");
        workflow.createArchive(local,Map.of(source,"world/data.txt"),6,null,null);
        assertFalse(Files.exists(local));
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("delete-backup.zip")));
            assertEquals(1,new BackupOwnershipStore(storage,RemotePath.of(""),"delete-test").list().size());
        }
    }

    @Test void independentOwnershipWithoutRetentionKeepsManagedArchivesVerifiableAndDownloadable() throws Exception {
        String remoteDirectory = "ownership-no-retention-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "independent-owner", false, "", 0, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path firstSource = Files.writeString(temp.resolve("ownership-no-retention-first.txt"), "first complete managed archive");
        Path secondSource = Files.writeString(temp.resolve("ownership-no-retention-second.txt"), "second complete managed archive");
        Path local = Files.createDirectories(temp.resolve("ownership-no-retention-local"));
        Path first = local.resolve("first.zip"), second = local.resolve("second.zip");
        workflow.createArchive(first, Map.of(firstSource, "world/data.txt"), 6, null, null);
        workflow.createArchive(second, Map.of(secondSource, "world/data.txt"), 6, null, null);

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("first.zip")));
            assertTrue(storage.exists(RemotePath.of("second.zip")), "disabled retention must not prune prior managed archives");
            var ownership = new BackupOwnershipStore(storage, RemotePath.of(""), "independent-owner");
            assertEquals(2, ownership.list().size());
            var inventory = new RemoteBackupInventory(storage).scan(RemotePath.of(""));
            assertTrue(inventory.complete(), inventory.diagnostics().toString());
            assertEquals(2, inventory.entries().size());
            var verifier = new RemoteBackupVerifier(storage);
            for (var entry : inventory.entries()) {
                assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, verifier.verify(RemotePath.of(""), entry).status());
            }
            var selected = inventory.entries().stream().filter(entry -> entry.path().equals(RemotePath.of("second.zip"))).findFirst().orElseThrow();
            Path downloads = Files.createDirectory(temp.resolve("ownership-no-retention-downloads"));
            var downloaded = new RemoteBackupDownloader(storage).download(RemotePath.of(""), selected, downloads);
            assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, downloaded.status(), downloaded.detail().orElse(""));
            Path restored = Files.createDirectory(temp.resolve("ownership-no-retention-restored"));
            ZipArchives.extract(downloaded.localArchive().orElseThrow(), restored, false, ExtractionLimits.defaults(), null);
            assertEquals("second complete managed archive", Files.readString(restored.resolve("world/data.txt")));
        }
    }

    @Test void sambaStreamingHonorsRecoveryBoundariesAndLimitFailurePreservesExistingManagedData() throws Exception {
        String compatibleNamespace="archive-limits-compatible-"+UUID.randomUUID();
        var compatibleSettings=new SmbAddonSettings(SAMBA.getHost(),SAMBA.getMappedPort(445),SHARE,compatibleNamespace,"",USER,"",PASSWORD,
                5,20,false,false,VerificationPolicy.SHA256,false,true,"limit-compatible",false,"",0,0,0,BackupCreationMode.REMOTE_ONLY);
        Path payload=Files.writeString(temp.resolve("samba-limit-payload"),"12345678");
        Path empty=Files.createFile(temp.resolve("samba-limit-empty"));
        Path assigned=temp.resolve("samba-limits-local/compatible.zip");
        ExtractionLimits exact=new ExtractionLimits(2,8,8);
        SmbArchivalWorkflow compatible=new SmbArchivalWorkflow(()->compatibleSettings,ignored->null,SmbStorage::new,()->null,()->exact);
        long returned=compatible.createArchive(assigned,Map.of(payload,"world/data.bin",empty,"world/empty.bin"),6,null,null);
        assertFalse(Files.exists(assigned));
        try(Storage storage=new SmbStorage(compatibleSettings.toSmbConfiguration(ignored->null))) {
            RemotePath archive=RemotePath.of("compatible.zip");
            var record=new BackupOwnershipStore(storage,RemotePath.of(""),"limit-compatible").read(archive).orElseThrow();
            assertEquals(returned,storage.metadata(archive).orElseThrow().size());
            assertEquals(returned,record.size());
            assertEquals(new BackupService(storage).sha256(archive),record.sha256());
            Path restored=temp.resolve("samba-limits-restored");
            new BackupService(storage).restore(archive,restored,new RestoreOptions(false,exact,temp,returned,record.sha256()),null);
            assertEquals("12345678",Files.readString(restored.resolve("world/data.bin")));
            assertEquals(0,Files.size(restored.resolve("world/empty.bin")));
        }

        String failureNamespace="archive-limits-failure-"+UUID.randomUUID();
        var retentionSettings=new SmbAddonSettings(SAMBA.getHost(),SAMBA.getMappedPort(445),SHARE,failureNamespace,"",USER,"",PASSWORD,
                5,20,false,false,VerificationPolicy.SHA256,false,true,"limit-protected",true,"",1,0,0,BackupCreationMode.REMOTE_ONLY);
        SmbArchivalWorkflow seed=new SmbArchivalWorkflow(()->retentionSettings,ignored->null,SmbStorage::new);
        Path oldSource=Files.writeString(temp.resolve("samba-limit-old"),"old managed bytes");
        seed.createArchive(temp.resolve("samba-limit-old-local/old.zip"),Map.of(oldSource,"old.txt"),6,null,null);
        byte[] oldArchive;
        List<ManagedBackup> oldRecords;
        byte[] unrelated="unrelated finalized remote file".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try(Storage storage=new SmbStorage(retentionSettings.toSmbConfiguration(ignored->null))) {
            oldArchive=storageBytes(storage,RemotePath.of("old.zip"));
            try(OutputStream out=storage.openOutput(RemotePath.of("unrelated.zip"),false)){out.write(unrelated);}
            oldRecords=new BackupOwnershipStore(storage,RemotePath.of(""),"limit-protected").list();
        }
        Path oversized=Files.write(temp.resolve("samba-limit-oversized"),new byte[9]);
        SmbArchivalWorkflow constrained=new SmbArchivalWorkflow(()->retentionSettings,ignored->null,SmbStorage::new,()->null,
                ()->new ExtractionLimits(1,8,8));
        Path failedLocal=temp.resolve("samba-limit-failed-local/too-large.zip");
        IOException failure=assertThrows(IOException.class,()->constrained.createArchive(failedLocal,Map.of(oversized,"too-large.bin"),6,null,null));
        assertTrue(failure.getMessage().contains("uncompressed byte limit"));
        assertFalse(Files.exists(failedLocal));
        try(Storage storage=new SmbStorage(retentionSettings.toSmbConfiguration(ignored->null))) {
            assertFalse(storage.exists(RemotePath.of("too-large.zip")));
            assertArrayEquals(oldArchive,storageBytes(storage,RemotePath.of("old.zip")));
            assertArrayEquals(unrelated,storageBytes(storage,RemotePath.of("unrelated.zip")));
            assertEquals(oldRecords,new BackupOwnershipStore(storage,RemotePath.of(""),"limit-protected").list());
            assertFalse(storage.list(RemotePath.of("")).stream().anyMatch(metadata->metadata.path().toString().endsWith(".part")));
        }
    }

    @Test void independentOwnershipAllowsLocalDeletionAndNativeMissingArchivePreparationWithoutRetention() throws Exception {
        String remoteDirectory = "ownership-delete-no-retention-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true, true, "delete-independent", false, "", 0, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path marker = Files.writeString(temp.resolve("ownership-delete-no-retention-marker.txt"), "managed local-deletion recovery");
        Path local = Files.createDirectories(temp.resolve("ownership-delete-no-retention-local")).resolve("survivor.zip");

        workflow.createArchive(local, Map.of(marker, "world/marker.txt"), 6, null, null);
        assertFalse(Files.exists(local), "confirmed managed ownership permits configured local deletion without retention");
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("survivor.zip")));
            assertEquals(1, new BackupOwnershipStore(storage, RemotePath.of(""), "delete-independent").list().size());
        }

        Path destination = Files.createDirectory(temp.resolve("ownership-delete-no-retention-restored"));
        workflow.restoreArchive(local, destination, null);
        assertEquals("managed local-deletion recovery", Files.readString(destination.resolve("world/marker.txt")));
        assertFalse(Files.exists(local), "restore preparation must not recreate the deleted FTB archive");
    }

    @Test void remoteOnlyWithoutRetentionKeepsManagedBackupsVerifiableAndRestorable() throws Exception {
        String remoteDirectory = "remote-only-no-retention-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "remote-only-owner", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path firstSource = Files.writeString(temp.resolve("remote-only-first.txt"), "first remote-only backup");
        Path secondSource = Files.writeString(temp.resolve("remote-only-second.txt"), "second remote-only backup");
        Path assigned = Files.createDirectories(temp.resolve("remote-only-assigned"));
        Path first = assigned.resolve("first.zip"), second = assigned.resolve("second.zip");

        long firstBytes = workflow.createArchive(first, Map.of(firstSource, "world/first.txt"), 4, null, null);
        long secondBytes = workflow.createArchive(second, Map.of(secondSource, "world/second.txt"), 7, null, null);

        assertFalse(Files.exists(first));
        assertFalse(Files.exists(second));
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("first.zip")));
            assertTrue(storage.exists(RemotePath.of("second.zip")));
            var ownership = new BackupOwnershipStore(storage, RemotePath.of(""), "remote-only-owner");
            var firstRecord = ownership.read(RemotePath.of("first.zip")).orElseThrow();
            var secondRecord = ownership.read(RemotePath.of("second.zip")).orElseThrow();
            assertEquals(firstBytes, firstRecord.size());
            assertEquals(secondBytes, secondRecord.size());
            assertEquals(2, ownership.list().size(), "disabled retention must preserve all managed remote backups");
            var inventory = new RemoteBackupInventory(storage).scan(RemotePath.of(""));
            assertTrue(inventory.complete(), inventory.diagnostics().toString());
            var secondEntry = inventory.entries().stream().filter(entry -> entry.path().equals(RemotePath.of("second.zip"))).findFirst().orElseThrow();
            assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, new RemoteBackupVerifier(storage).verify(RemotePath.of(""), secondEntry).status());
            assertEquals(secondRecord.sha256(), new BackupService(storage).sha256(RemotePath.of("second.zip")));
        }

        Path restored = Files.createDirectory(temp.resolve("remote-only-restored"));
        workflow.restoreArchive(first, restored, null);
        assertEquals("first remote-only backup", Files.readString(restored.resolve("world/first.txt")));
        assertFalse(Files.exists(first), "remote restoration must not create an FTB local archive");
    }

    @Test void remoteOnlyRetentionPreservesUnmanagedAndOtherOwnerArchives() throws Exception {
        String remoteDirectory = "remote-only-retention-" + UUID.randomUUID();
        var ownerSettings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "retention-owner", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        Path sharedRoot = Files.createDirectories(temp.resolve("remote-only-retention-local"));
        Path unmanagedSource = Files.writeString(temp.resolve("remote-only-unmanaged.txt"), "unmanaged archive is preserved");
        try (Storage storage = new SmbStorage(ownerSettings.toSmbConfiguration(ignored -> null))) {
            var unmanaged = new BackupService(storage).create(com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest.of(List.of(
                    com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry.file(unmanagedSource, "unmanaged.txt"))),
                    RemotePath.of("unmanaged.zip"), new BackupOptions(6, VerificationPolicy.SHA256, ExtractionLimits.defaults()), null);
            assertTrue(unmanaged.archiveResult().archiveBytes() > 0);
        }
        var foreignSettings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "foreign-owner", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        SmbArchivalWorkflow foreignWorkflow = new SmbArchivalWorkflow(() -> foreignSettings, ignored -> null, SmbStorage::new);
        Path foreignSource = Files.writeString(temp.resolve("remote-only-foreign.txt"), "foreign managed archive is preserved");
        foreignWorkflow.createArchive(sharedRoot.resolve("foreign.zip"), Map.of(foreignSource, "foreign.txt"), 6, null, null);

        var retentionSettings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "retention-owner", true, "", 1, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        SmbArchivalWorkflow retentionWorkflow = new SmbArchivalWorkflow(() -> retentionSettings, ignored -> null, SmbStorage::new);
        Path oldSource = Files.writeString(temp.resolve("remote-only-retention-old.txt"), "old managed archive");
        Path currentSource = Files.writeString(temp.resolve("remote-only-retention-current.txt"), "current managed archive");
        retentionWorkflow.createArchive(sharedRoot.resolve("old.zip"), Map.of(oldSource, "old.txt"), 6, null, null);
        retentionWorkflow.createArchive(sharedRoot.resolve("current.zip"), Map.of(currentSource, "current.txt"), 6, null, null);

        try (Storage storage = new SmbStorage(retentionSettings.toSmbConfiguration(ignored -> null))) {
            assertFalse(storage.exists(RemotePath.of("old.zip")), "count retention prunes the older same-owner archive");
            assertTrue(storage.exists(RemotePath.of("current.zip")));
            assertTrue(storage.exists(RemotePath.of("unmanaged.zip")), "unmanaged archives are never pruned");
            assertTrue(storage.exists(RemotePath.of("foreign.zip")), "other-owner archives are never pruned");
            assertTrue(new BackupOwnershipStore(storage, RemotePath.of(""), "retention-owner").read(RemotePath.of("current.zip")).isPresent());
            assertTrue(new BackupOwnershipStore(storage, RemotePath.of(""), "foreign-owner").read(RemotePath.of("foreign.zip")).isPresent());
        }
    }

    @Test void remoteOnlyOwnershipFailurePreservesFinalSambaArchiveWithoutLocalFallbackOrRecord() throws Exception {
        String remoteDirectory = "remote-only-owner-failure-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "remote-only-failure", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        AtomicInteger connections = new AtomicInteger();
        SmbArchivalWorkflow.StorageFactory failingOwnerWrite = configuration -> {
            Storage storage = new SmbStorage(configuration);
            return connections.incrementAndGet() == 2 ? failOwnershipRecordWrites(storage) : storage;
        };
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, failingOwnerWrite);
        Path source = Files.writeString(temp.resolve("remote-only-owner-failure.txt"), "published before owner write failure");
        Path assigned = temp.resolve("remote-only-owner-failure-local/backup.zip");

        IOException failure = assertThrows(IOException.class, () -> workflow.createArchive(assigned,
                Map.of(source, "world/marker.txt"), 6, null, logs::add));

        assertTrue(failure.getMessage().contains("ownership registration"));
        assertFalse(Files.exists(assigned));
        assertTrue(logs.stream().anyMatch(line -> line.contains("without confirmed managed recovery eligibility")));
        assertFalse(String.join("\n", logs).contains(PASSWORD));
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("backup.zip")), "the finalized archive remains recoverable for manual handling");
            assertTrue(new BackupOwnershipStore(storage, RemotePath.of(""), "remote-only-failure").read(RemotePath.of("backup.zip")).isEmpty());
            assertEquals(List.of("backup.zip"), archiveDigests(storage).keySet().stream().toList());
        }
    }

    @Test void remoteOnlyFinalNameCollisionPreservesExistingSambaArchiveAndOwnership() throws Exception {
        String remoteDirectory = "remote-only-collision-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "collision-owner", false, "", 0, 0, 0,
                BackupCreationMode.REMOTE_ONLY);
        Path marker = Files.writeString(temp.resolve("remote-only-collision-existing.txt"), "original remote object");
        Path assigned = Files.createDirectories(temp.resolve("remote-only-collision-local"));
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        workflow.createArchive(assigned.resolve("same.zip"), Map.of(marker, "marker.txt"), 6, null, null);
        byte[] before;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null));
             InputStream input = storage.openInput(RemotePath.of("same.zip"))) {
            before = input.readAllBytes();
        }
        Path other = Files.writeString(temp.resolve("remote-only-collision-new.txt"), "must not replace original");

        assertThrows(IOException.class, () -> workflow.createArchive(assigned.resolve("same.zip"), Map.of(other, "marker.txt"), 6, null, null));

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null));
             InputStream input = storage.openInput(RemotePath.of("same.zip"))) {
            assertArrayEquals(before, input.readAllBytes());
            assertTrue(new BackupOwnershipStore(storage, RemotePath.of(""), "collision-owner").read(RemotePath.of("same.zip")).isPresent());
            assertEquals(List.of("same.zip"), archiveDigests(storage).keySet().stream().toList());
        }
        assertFalse(Files.exists(assigned.resolve("same.zip")));
    }

    @Test void unmanagedPublicationWithLocalDeletionConfiguredPreservesLocalFallback() throws Exception {
        String remoteDirectory = "unmanaged-delete-protection-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true);
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path marker = Files.writeString(temp.resolve("unmanaged-delete-protection-marker.txt"), "retain local unmanaged fallback");
        Path local = Files.createDirectories(temp.resolve("unmanaged-delete-protection-local")).resolve("unmanaged.zip");

        workflow.createArchive(local, Map.of(marker, "world/marker.txt"), 6, null, logs::add);

        assertTrue(Files.isRegularFile(local));
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership.enabled") && line.contains("without enabling remote retention")));
        assertFalse(String.join("\n", logs).contains(PASSWORD));
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("unmanaged.zip")));
            assertTrue(new BackupOwnershipStore(storage, RemotePath.of(""), "arbitrary-owner").list().isEmpty());
        }
    }

    @Test void ownershipRegistrationFailureAfterSambaPublicationPreservesLocalAndRemoteArchives() throws Exception {
        String remoteDirectory = "ownership-failure-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "ownership-failure", 10, 0, 0);
        Path local = Files.createDirectories(temp.resolve("ownership-failure-local"));
        Path olderSource = Files.writeString(temp.resolve("ownership-failure-older.txt"), "unrelated existing managed backup");
        SmbArchivalWorkflow seed = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path olderArchive = local.resolve("older.zip");
        seed.createArchive(olderArchive, Map.of(olderSource, "world/data.txt"), 6, null, null);
        Map<String, String> unrelatedBefore;
        ManagedBackup unrelatedRecord;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            unrelatedBefore = archiveDigests(storage);
            unrelatedRecord = new BackupOwnershipStore(storage, RemotePath.of(""), "ownership-failure").read(RemotePath.of("older.zip")).orElseThrow();
        }

        AtomicInteger connections = new AtomicInteger();
        List<String> logs = new ArrayList<>();
        SmbArchivalWorkflow.StorageFactory failingOwnershipFactory = configuration -> {
            Storage storage = new SmbStorage(configuration);
            return connections.incrementAndGet() == 2 ? failOwnershipRecordWrites(storage) : storage;
        };
        SmbAddonSettings deleting = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true, true, "ownership-failure", 10, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> deleting, ignored -> null, failingOwnershipFactory);
        Path source = Files.writeString(temp.resolve("ownership-failure-current.txt"), "new published current backup");
        Path archive = local.resolve("current.zip");

        long reportedSize = workflow.createArchive(archive, Map.of(source, "world/data.txt"), 6, null, logs::add);

        assertTrue(Files.isRegularFile(archive), "local fallback remains when the remote owner record cannot be written");
        assertTrue(Files.size(archive) > 0);
        assertTrue(logs.stream().anyMatch(line -> line.contains("ownership registration failed")));
        assertFalse(String.join("\n", logs).contains(PASSWORD));
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertTrue(storage.exists(RemotePath.of("current.zip")), "finalized SMB backup is not deleted on metadata failure");
            assertEquals(reportedSize, storage.metadata(RemotePath.of("current.zip")).orElseThrow().size());
            var ownership = new BackupOwnershipStore(storage, RemotePath.of(""), "ownership-failure");
            assertTrue(ownership.read(RemotePath.of("current.zip")).isEmpty(), "no misleading ownership record exists");
            assertEquals(unrelatedRecord, ownership.read(RemotePath.of("older.zip")).orElseThrow());
            assertEquals(unrelatedBefore.get("older.zip"), archiveDigests(storage).get("older.zip"),
                    "preexisting remote archives remain unchanged while the new current archive is published");
        }
    }

    private static Storage failOwnershipRecordWrites(Storage delegate) {
        return new Storage() {
            @Override public InputStream openInput(RemotePath path) throws StorageException { return delegate.openInput(path); }
            @Override public OutputStream openOutput(RemotePath path) throws StorageException { return openOutput(path, false); }
            @Override public OutputStream openOutput(RemotePath path, boolean overwrite) throws StorageException {
                if (path.toString().contains(".ftbbackupssmb"))
                    throw new StorageException(StorageException.Kind.PERMISSION_DENIED, "controlled owner metadata write failure", null);
                return delegate.openOutput(path, overwrite);
            }
            @Override public boolean exists(RemotePath path) throws StorageException { return delegate.exists(path); }
            @Override public Optional<FileMetadata> metadata(RemotePath path) throws StorageException { return delegate.metadata(path); }
            @Override public List<FileMetadata> list(RemotePath directory) throws StorageException { return delegate.list(directory); }
            @Override public void createDirectories(RemotePath directory) throws StorageException { delegate.createDirectories(directory); }
            @Override public void delete(RemotePath path) throws StorageException { delegate.delete(path); }
            @Override public void move(RemotePath source, RemotePath target) throws StorageException { delegate.move(source, target); }
            @Override public void move(RemotePath source, RemotePath target, boolean overwrite) throws StorageException { delegate.move(source, target, overwrite); }
            @Override public void close() throws StorageException { delegate.close(); }
        };
    }

    @Test void missingLocalFtbArchiveCanBePreparedFromManagedSambaAndCleanedUp() throws Exception {
        String remoteDirectory = "restore-preparation-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true, true, "restore-preparation", 5, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path marker = Files.writeString(temp.resolve("restore-preparation-marker.txt"), "verified-restoration-preparation");
        Path backups = Files.createDirectories(temp.resolve("restore-preparation-backups"));
        Path localArchive = backups.resolve("survivor.zip");

        workflow.createArchive(localArchive, Map.of(marker, "world/marker.txt"), 6, null, null);
        assertFalse(Files.exists(localArchive), "local-after-upload removes the FTB ZIP after managed publication");

        Map<String, String> remoteBefore;
        List<ManagedBackup> ownershipBefore;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            remoteBefore = archiveDigests(storage);
            ownershipBefore = new BackupOwnershipStore(storage, RemotePath.of(""), "restore-preparation").list();
            assertEquals(1, ownershipBefore.size());
        }

        Path staging = temp.resolve("restore-preparation-staging");
        RestoreArchivePreparer preparer = new RestoreArchivePreparer(() -> settings, ignored -> null, SmbStorage::new, staging);
        Path operationDirectory;
        try (PreparedRestoreArchive prepared = preparer.prepare(localArchive)) {
            operationDirectory = prepared.archive().getParent();
            assertEquals(PreparedRestoreArchive.Source.VERIFIED_REMOTE, prepared.source());
            RemoteBackupDownloadResult transfer = prepared.downloadResult().orElseThrow();
            assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, transfer.status());
            assertEquals(ownershipBefore.getFirst().size(), Files.size(prepared.archive()));
            assertEquals(ownershipBefore.getFirst().sha256(), transfer.actualSha256().orElseThrow());
            assertEquals(ownershipBefore.getFirst().size(), transfer.transferredBytes().orElseThrow());
            assertTrue(transfer.zipValidated());
            assertTrue(ZipArchives.validate(prepared.archive(), ExtractionLimits.defaults()).files() > 0);
        }
        assertFalse(Files.exists(operationDirectory), "closing the handle removes its operation-owned archive directory");

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertEquals(remoteBefore, archiveDigests(storage));
            assertEquals(ownershipBefore, new BackupOwnershipStore(storage, RemotePath.of(""), "restore-preparation").list());
        }
    }

    @Test void sharedRestorationWorkflowRestoresDeletedLocalArchiveFromSambaAndRejectsCorruption() throws Exception {
        String remoteDirectory = "workflow-restore-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, true, true, "workflow-restore", 5, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path marker = Files.writeString(temp.resolve("workflow-restore-marker.txt"), "verified remote restore marker");
        Path indexedArchive = Files.createDirectories(temp.resolve("workflow-restore-ftb-index")).resolve("survivor.zip");
        workflow.createArchive(indexedArchive, Map.of(marker, "world/restore-marker.txt"), 6, null, null);
        assertFalse(Files.exists(indexedArchive), "the original FTB archive was deleted after verified publication");
        var restorationSettings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false);
        SmbArchivalWorkflow restoreWorkflow = new SmbArchivalWorkflow(() -> restorationSettings, ignored -> null, SmbStorage::new);

        byte[] originalArchive;
        Map<String, String> archiveDigestsBefore;
        List<ManagedBackup> ownershipBefore;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            try (InputStream input = storage.openInput(RemotePath.of("survivor.zip"))) {
                originalArchive = input.readAllBytes();
            }
            archiveDigestsBefore = archiveDigests(storage);
            ownershipBefore = new BackupOwnershipStore(storage, RemotePath.of(""), "workflow-restore").list();
            assertEquals(1, ownershipBefore.size());

            byte[] replacement = originalArchive.clone();
            replacement[replacement.length / 2] ^= 1;
            try (OutputStream output = storage.openOutput(RemotePath.of("survivor.zip"), true)) {
                output.write(replacement);
            }
        }

        Path failedDestination = Files.createDirectories(temp.resolve("workflow-restore-failed-destination"));
        Files.writeString(failedDestination.resolve("sentinel.txt"), "unchanged");
        var integrityFailure = assertThrows(RestoreArchivePreparer.PreparationException.class,
                () -> restoreWorkflow.restoreArchive(indexedArchive, failedDestination, null));
        assertEquals(RestoreArchivePreparer.Reason.INTEGRITY_FAILURE, integrityFailure.reason());
        assertEquals("unchanged", Files.readString(failedDestination.resolve("sentinel.txt")));
        try (var entries = Files.list(failedDestination)) { assertEquals(1, entries.count()); }

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null));
             OutputStream output = storage.openOutput(RemotePath.of("survivor.zip"), true)) {
            output.write(originalArchive);
        }

        Path destination = Files.createDirectories(temp.resolve("workflow-restore-destination"));
        Files.writeString(destination.resolve("unrelated.txt"), "overlay content remains");
        List<String> progress = new ArrayList<>();
        restoreWorkflow.restoreArchive(indexedArchive, destination, progress::add);
        assertEquals("verified remote restore marker", Files.readString(destination.resolve("world/restore-marker.txt")));
        assertEquals("overlay content remains", Files.readString(destination.resolve("unrelated.txt")));
        assertEquals(List.of("world/restore-marker.txt"), progress);
        assertFalse(Files.exists(indexedArchive), "remote fallback does not recreate a permanent local index archive");
        Path staging = indexedArchive.getParent().resolve(".ftbbackupssmb-restore-staging");
        try (var entries = Files.list(staging)) { assertEquals(0, entries.count(), "private archive staging is removed"); }

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertEquals(archiveDigestsBefore, archiveDigests(storage));
            assertEquals(ownershipBefore, new BackupOwnershipStore(storage, RemotePath.of(""), "workflow-restore").list());
        }
    }

    @Test void asynchronousAdministratorOperationsVerifyAndRestoreARealRetentionSurvivor() throws Exception {
        String remoteDirectory = "async-admin-" + UUID.randomUUID();
        var settings = new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", PASSWORD,
                5, 20, false, false, VerificationPolicy.SHA256, false, true, "async-admin", 2, 0, 0);
        SmbArchivalWorkflow workflow = new SmbArchivalWorkflow(() -> settings, ignored -> null, SmbStorage::new);
        Path local = Files.createDirectories(temp.resolve("async-admin-local"));
        Path markerOne = Files.writeString(temp.resolve("async-admin-one.txt"), "surviving backup two");
        Path markerTwo = Files.writeString(temp.resolve("async-admin-two.txt"), "surviving backup three");
        Path markerThree = Files.writeString(temp.resolve("async-admin-three.txt"), "current backup three");
        Path first = local.resolve("admin-one.zip"), second = local.resolve("admin-two.zip"), third = local.resolve("admin-three.zip");
        workflow.createArchive(first, Map.of(markerOne, "world/marker.txt"), 6, null, null);
        workflow.createArchive(second, Map.of(markerTwo, "world/marker.txt"), 6, null, null);
        workflow.createArchive(third, Map.of(markerThree, "world/marker.txt"), 6, null, null);
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            storage.upload(first, RemotePath.of("unmanaged.zip"));
            assertFalse(storage.exists(RemotePath.of("admin-one.zip")));
            assertTrue(storage.exists(RemotePath.of("admin-two.zip")));
            assertTrue(storage.exists(RemotePath.of("admin-three.zip")));
        }

        Path downloads = Files.createDirectory(temp.resolve("async-admin-downloads"));
        AtomicReference<SmbAddonSettings> current = new AtomicReference<>(settings);
        RemoteBackupAdministration administration = new RemoteBackupAdministration(current::get, ignored -> null,
                SmbStorage::new, downloads);
        Map<String, String> before;
        List<ManagedBackup> recordsBefore;
        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            before = archiveDigests(storage);
            recordsBefore = new BackupOwnershipStore(storage, RemotePath.of(""), "async-admin").list();
            assertEquals(2, recordsBefore.size());
        }

        try (RemoteBackupOperationManager manager = new RemoteBackupOperationManager(administration)) {
            var inventoryCompletion = await(manager.submit(RemoteBackupAdministration.inventory()));
            assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED, inventoryCompletion.status());
            var inventory = inventoryCompletion.result().orElseThrow().value().orElseThrow();
            assertTrue(inventory.complete(), inventory.diagnostics().toString());
            assertEquals(3, inventory.entries().size());
            assertTrue(inventory.entries().stream().anyMatch(entry -> entry.path().equals(RemotePath.of("admin-three.zip"))
                    && entry.status() == RemoteBackupEntry.Status.MANAGED_SIZE_MATCH));
            assertTrue(inventory.entries().stream().anyMatch(entry -> entry.path().equals(RemotePath.of("unmanaged.zip"))
                    && entry.status() == RemoteBackupEntry.Status.UNMANAGED));

            var inspected = await(manager.submit(RemoteBackupAdministration.inspect("admin-three.zip")));
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH,
                    inspected.result().orElseThrow().value().orElseThrow().entry().orElseThrow().status());
            var verified = await(manager.submit(RemoteBackupAdministration.verify("admin-three.zip")));
            var verification = verified.result().orElseThrow().value().orElseThrow();
            assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, verification.status());
            assertEquals(recordsBefore.stream().filter(record -> record.archive().equals(RemotePath.of("admin-three.zip")))
                    .findFirst().orElseThrow().sha256(), verification.actualSha256().orElseThrow());

            var downloaded = await(manager.submit(RemoteBackupAdministration.download("admin-three.zip")));
            RemoteBackupDownloadResult download = downloaded.result().orElseThrow().value().orElseThrow();
            assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, download.status());
            assertEquals(download.expectedSha256(), download.actualSha256());
            assertEquals(download.expectedSizeBytes().getAsLong(), Files.size(download.localArchive().orElseThrow()));
            Path restored = Files.createDirectory(temp.resolve("async-admin-restored"));
            com.trickshotmlg.ftbbackupssmb.archival.ZipArchives.extract(download.localArchive().orElseThrow(), restored,
                    false, com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults(), null);
            assertEquals("current backup three", Files.readString(restored.resolve("world/marker.txt")));

            Files.writeString(downloads.resolve("admin-three.zip"), "keep existing local archive");
            var collision = await(manager.submit(RemoteBackupAdministration.download("admin-three.zip")));
            assertEquals(RemoteBackupDownloadResult.Status.DESTINATION_EXISTS,
                    collision.result().orElseThrow().value().orElseThrow().status());
            assertEquals("keep existing local archive", Files.readString(downloads.resolve("admin-three.zip")));

            var unmanaged = await(manager.submit(RemoteBackupAdministration.download("unmanaged.zip")));
            assertEquals(RemoteBackupDownloadResult.Status.UNMANAGED_ARCHIVE,
                    unmanaged.result().orElseThrow().value().orElseThrow().status());

            current.set(new SmbAddonSettings(SAMBA.getHost(), SAMBA.getMappedPort(445), SHARE, remoteDirectory, "", USER, "", "incorrect-test-password",
                    5, 20, false, false, VerificationPolicy.SHA256, false));
            var authFailure = await(manager.submit(RemoteBackupAdministration.inventory()));
            assertEquals(RemoteBackupOperationManager.CompletionStatus.FAILED, authFailure.status());
            assertEquals(RemoteBackupOperationResult.FailureKind.AUTHENTICATION_FAILED,
                    authFailure.result().orElseThrow().failure().orElseThrow().kind());
            current.set(settings);
            var recovered = await(manager.submit(RemoteBackupAdministration.inventory()));
            assertEquals(RemoteBackupOperationManager.CompletionStatus.COMPLETED, recovered.status());
            assertTrue(manager.shutdown(Duration.ofSeconds(5)).terminated());
        }

        try (Storage storage = new SmbStorage(settings.toSmbConfiguration(ignored -> null))) {
            assertEquals(before, archiveDigests(storage), "administrator operations must not mutate remote archives");
            assertEquals(recordsBefore, new BackupOwnershipStore(storage, RemotePath.of(""), "async-admin").list(),
                    "administrator operations must not mutate ownership metadata");
        }
    }

    private static <T> RemoteBackupOperationManager.OperationCompletion<T> await(
            RemoteBackupOperationManager.Submission<T> submission) throws Exception {
        assertEquals(RemoteBackupOperationManager.SubmissionStatus.ACCEPTED, submission.status());
        return submission.completion().orElseThrow().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static Map<String, String> archiveDigests(Storage storage) throws Exception {
        Map<String, String> digests = new TreeMap<>();
        BackupService backups = new BackupService(storage);
        for (FileMetadata entry : storage.list(RemotePath.of("")))
            if (!entry.directory() && entry.path().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                digests.put(entry.path().toString(), backups.sha256(entry.path()));
        return digests;
    }

    private static byte[] storageBytes(Storage storage,RemotePath path)throws IOException {
        try(InputStream input=storage.openInput(path)){return input.readAllBytes();}
    }
}
