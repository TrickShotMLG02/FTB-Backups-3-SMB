package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.*;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import java.nio.file.*;
import java.time.*;
import java.util.*;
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
}
