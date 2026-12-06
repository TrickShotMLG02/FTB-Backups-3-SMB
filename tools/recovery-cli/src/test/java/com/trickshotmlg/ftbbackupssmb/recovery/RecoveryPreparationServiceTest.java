package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.BackupOwnershipStore;
import com.trickshotmlg.ftbbackupssmb.backup.ManagedBackup;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.RemoteBackupAdministration;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryPreparationServiceTest {
    @TempDir Path temp;

    @Test void preparesCompleteManagedArchiveAndKeepsContentsSeparateFromCredentialFreeMetadata() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("world/level.dat", "level marker", "world/region/r.0.0.mca", "region marker",
                "custom/extra.txt", "extra marker"));
        remote.put("survival world.zip", zip);
        register(remote, "survival world.zip", zip);
        Path output = Files.createDirectory(temp.resolve("recovery output"));
        Path unrelated = Files.createDirectory(output.resolve("keep-me"));
        Files.writeString(unrelated.resolve("note.txt"), "untouched");

        RecoveryPreparationService.ArchiveExtractor markerOrdering = (archive, destination, limits, progress) -> {
            assertFalse(Files.exists(destination.getParent().resolve("READY")));
            assertFalse(Files.exists(destination.getParent().resolve("recovery-manifest.json")));
            return defaultExtractor().extract(archive, destination, limits, progress);
        };
        RecoveryPreparationService.PreparedRecovery prepared = service(remote, markerOrdering)
                .prepare("survival world.zip", output, Optional.empty());

        assertTrue(Files.isRegularFile(prepared.recoveryDirectory().resolve("READY")));
        assertEquals("level marker", Files.readString(prepared.contentsDirectory().resolve("world/level.dat")));
        assertEquals("region marker", Files.readString(prepared.contentsDirectory().resolve("world/region/r.0.0.mca")));
        assertEquals("extra marker", Files.readString(prepared.contentsDirectory().resolve("custom/extra.txt")));
        String manifest = Files.readString(prepared.recoveryDirectory().resolve("recovery-manifest.json"));
        assertTrue(manifest.contains("survival world.zip"));
        assertTrue(manifest.contains("test-owner"));
        assertTrue(manifest.contains(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(zip))));
        assertTrue(manifest.contains("SINGLE_CANDIDATE"));
        assertTrue(manifest.contains("world"));
        assertTrue(manifest.contains("custom/"));
        assertTrue(manifest.contains("\"worldLoadabilityTested\": false"));
        assertTrue(manifest.contains("\"activationPerformed\": false"));
        assertFalse(manifest.contains("direct-disposable-secret"));
        assertFalse(Files.exists(prepared.recoveryDirectory().resolve("contents/recovery-manifest.json")));
        assertEquals("untouched", Files.readString(unrelated.resolve("note.txt")));
        assertEquals(2, Files.list(output).count());
        assertEquals(zip.length, prepared.verifiedArchiveBytes());
        assertEquals(RecoveryStructureInspector.Outcome.SINGLE_CANDIDATE, prepared.structuralInspection().outcome());
        assertEquals(List.of("world"), prepared.structuralInspection().candidatePaths());
    }

    @Test void sameSizeRemoteCorruptionFailsBeforeExtractionAndCleansOwnedOperationFiles() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] original = zip(Map.of("world/level.dat", "original"));
        remote.put("world.zip", original);
        register(remote, "world.zip", original);
        byte[] corrupt = original.clone();
        corrupt[corrupt.length / 2] ^= 1;
        assertEquals(original.length, corrupt.length);
        remote.put("world.zip", corrupt);
        Path output = Files.createDirectory(temp.resolve("output"));
        Path unrelated = Files.writeString(output.resolve("unrelated.txt"), "preserve");

        RecoveryPreparationService.PreparationException failure = assertThrows(
                RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("world.zip", output, Optional.empty()));

        assertEquals(RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE, failure.exitCode());
        assertTrue(failure.getMessage().contains("SHA-256"));
        assertEquals("preserve", Files.readString(unrelated));
        assertEquals(1, Files.list(output).count());
    }

    @Test void rejectsUnmanagedAndOwnershipVerifiedInvalidZipWithoutLeavingRecoveryDirectories() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        remote.put("unmanaged.zip", zip(Map.of("world/level.dat", "unmanaged")));
        byte[] invalidZip = "not a zip archive".getBytes(StandardCharsets.UTF_8);
        remote.put("invalid.zip", invalidZip);
        register(remote, "invalid.zip", invalidZip);
        Path output = Files.createDirectory(temp.resolve("output"));
        RecoveryPreparationService service = service(remote, defaultExtractor());

        var unmanaged = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service.prepare("unmanaged.zip", output, Optional.empty()));
        assertEquals(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, unmanaged.exitCode());
        var invalidArchive = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service.prepare("invalid.zip", output, Optional.empty()));
        assertEquals(RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE, invalidArchive.exitCode());
        assertEquals(0, Files.list(output).count());
    }

    @Test void archivesWithoutRecognizableWorldRootsStillPrepareSuccessfullyForManualInspection() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("server.properties", "preserved as archive content", "custom/mod-file.txt", "extra"));
        remote.put("server bundle.zip", zip);
        register(remote, "server bundle.zip", zip);
        Path output = Files.createDirectory(temp.resolve("output"));

        var prepared = service(remote, defaultExtractor()).prepare("server bundle.zip", output, Optional.empty());

        assertEquals(RecoveryStructureInspector.Outcome.NO_CANDIDATE, prepared.structuralInspection().outcome());
        assertTrue(Files.isRegularFile(prepared.recoveryDirectory().resolve("READY")));
        assertEquals("preserved as archive content", Files.readString(prepared.contentsDirectory().resolve("server.properties")));
    }

    @Test void manifestCreationFailureDoesNotLeaveAReadyRecovery() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("world/level.dat", "fixture"));
        remote.put("world.zip", zip);
        register(remote, "world.zip", zip);
        Path output = Files.createDirectory(temp.resolve("output"));
        RecoveryPreparationService.ArchiveExtractor manifestCollision = (archive, destination, limits, progress) -> {
            var result = defaultExtractor().extract(archive, destination, limits, progress);
            Files.writeString(destination.getParent().resolve("recovery-manifest.json"), "unexpected collision");
            return result;
        };

        var failure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, manifestCollision).prepare("world.zip", output, Optional.empty()));

        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, failure.exitCode());
        assertEquals(0, Files.list(output).count());
    }

    @Test void extractionFailureRemovesOnlyTheNewRecoveryAndPrivateStaging() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("world/level.dat", "world"));
        remote.put("world.zip", zip);
        register(remote, "world.zip", zip);
        Path output = Files.createDirectory(temp.resolve("output"));
        Path unrelated = Files.writeString(output.resolve("keep.txt"), "keep");
        RecoveryPreparationService.ArchiveExtractor failingExtractor = (archive, destination, limits, progress) -> {
            Files.writeString(destination.resolve("partial.txt"), "partial");
            throw new java.io.IOException("injected local failure");
        };

        RecoveryPreparationService.PreparationException failure = assertThrows(
                RecoveryPreparationService.PreparationException.class,
                () -> service(remote, failingExtractor).prepare("world.zip", output, Optional.empty()));

        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, failure.exitCode());
        assertEquals("keep", Files.readString(unrelated));
        assertEquals(1, Files.list(output).count());
    }

    @Test void stagingCleanupFailurePreservesItsUnrecognizedFileAndReportsIncompletePreparation() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("world/level.dat", "world"));
        remote.put("world.zip", zip);
        register(remote, "world.zip", zip);
        Path output = Files.createDirectory(temp.resolve("output"));
        RecoveryPreparationService.ArchiveExtractor leavesUnknownStagingFile = (archive, destination, limits, progress) -> {
            try (var input = Files.newInputStream(archive)) {
                var result = com.trickshotmlg.ftbbackupssmb.archival.ZipArchives.extract(input, destination, false, limits, progress);
                Files.writeString(archive.getParent().resolve("unknown.txt"), "preserve unrecognized resource");
                return result;
            }
        };

        var failure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, leavesUnknownStagingFile).prepare("world.zip", output, Optional.empty()));

        assertEquals(RecoveryExitCode.CLEANUP_FAILURE, failure.exitCode());
        assertTrue(failure.cleanupWarning().isPresent());
        assertEquals(0, Files.list(output).filter(path -> path.getFileName().toString().startsWith("ftbbackupssmb-recovery-")).count());
        Path staging;
        try (var children = Files.list(output)) {
            staging = children.filter(path -> path.getFileName().toString().startsWith(".ftbbackupssmb-prepare-")).findFirst().orElseThrow();
        }
        assertEquals("preserve unrecognized resource", Files.readString(staging.resolve("download/unknown.txt")));
    }

    @Test void insufficientSpaceAndStorageClosureFailureDoNotCreateReadyRecovery() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        byte[] zip = zip(Map.of("world/level.dat", "world"));
        remote.put("world.zip", zip);
        register(remote, "world.zip", zip);
        Path output = Files.createDirectory(temp.resolve("space"));
        RecoveryPreparationService noSpace = new RecoveryPreparationService(factory(remote), RecoveryCliTest.TEST_VERSION,
                Clock.fixed(Instant.EPOCH, ZoneOffset.UTC), ignored -> 0L, defaultExtractor());
        var spaceFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> noSpace.prepare("world.zip", output, Optional.empty()));
        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, spaceFailure.exitCode());
        assertEquals(0, Files.list(output).count());

        remote.closeFailure = true;
        var closeFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("world.zip", output, Optional.empty()));
        assertEquals(RecoveryExitCode.CLEANUP_FAILURE, closeFailure.exitCode());
        assertEquals(0, Files.list(output).count());

        var failedOperationAndClose = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("missing.zip", output, Optional.empty()));
        assertEquals(RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE, failedOperationAndClose.exitCode());
        assertTrue(failedOperationAndClose.cleanupWarning().isPresent());
    }

    @Test void rejectsOutputInsideKnownServerRootAndSymbolicLinkParents() throws Exception {
        RecoveryCliTest.InMemoryStorage remote = new RecoveryCliTest.InMemoryStorage();
        Path server = Files.createDirectory(temp.resolve("server"));
        var insideFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("world.zip", server, Optional.of(server)));
        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, insideFailure.exitCode());
        Path child = Files.createDirectory(server.resolve("child"));
        var normalizedAliasFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("world.zip", child.resolve(".."), Optional.of(server.resolve("."))));
        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, normalizedAliasFailure.exitCode());
        Path caseAlias = Path.of(server.toString().toUpperCase(java.util.Locale.ROOT));
        if (Files.isDirectory(caseAlias) && Files.isSameFile(caseAlias, server)) {
            var caseAliasFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                    () -> service(remote, defaultExtractor()).prepare("world.zip", server, Optional.of(caseAlias)));
            assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, caseAliasFailure.exitCode());
        }

        Path real = Files.createDirectory(temp.resolve("real-output"));
        Path link = temp.resolve("output-link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            return; // Windows test environments may not grant symbolic-link creation privileges.
        }
        var linkFailure = assertThrows(RecoveryPreparationService.PreparationException.class,
                () -> service(remote, defaultExtractor()).prepare("world.zip", link, Optional.empty()));
        assertEquals(RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE, linkFailure.exitCode());
    }

    private RecoveryPreparationService service(RecoveryCliTest.InMemoryStorage storage,
                                               RecoveryPreparationService.ArchiveExtractor extractor) {
        return new RecoveryPreparationService(factory(storage), RecoveryCliTest.TEST_VERSION, Clock.fixed(
                Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC), ignored -> 1_000_000_000L, extractor);
    }

    private static Function<Path, RemoteBackupAdministration> factory(RecoveryCliTest.InMemoryStorage remote) {
        SmbAddonSettings settings = new SmbAddonSettings("unused", 445, "share", "", "", "test-user", "", "direct-disposable-secret",
                5, 5, false, false, VerificationPolicy.SHA256, false);
        return destination -> new RemoteBackupAdministration(() -> settings, ignored -> null,
                ignored -> remote.handle(), destination);
    }

    private static RecoveryPreparationService.ArchiveExtractor defaultExtractor() {
        return (archive, destination, limits, progress) -> {
            try (var input = Files.newInputStream(archive)) {
                return com.trickshotmlg.ftbbackupssmb.archival.ZipArchives.extract(input, destination, false, limits, progress);
            }
        };
    }

    private static void register(RecoveryCliTest.InMemoryStorage storage, String name, byte[] bytes) throws Exception {
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        new BackupOwnershipStore(storage, RemotePath.of(""), "test-owner").publish(
                new ManagedBackup("test-owner", RemotePath.of(name), Instant.parse("2026-01-01T00:00:00Z"), bytes.length, sha));
    }

    private static byte[] zip(Map<String, String> entries) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream output = new ZipOutputStream(bytes)) {
            for (var entry : entries.entrySet()) {
                output.putNextEntry(new ZipEntry(entry.getKey()));
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
