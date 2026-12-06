package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.*;
import com.trickshotmlg.ftbbackupssmb.smb.*;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Complete orchestration checks against an isolated Samba share. */
class SambaBackupIntegrationTest {
    private static final String USER="backup_test",PASSWORD="test-only-password",SHARE="backups";
    @SuppressWarnings("resource")
    private static final GenericContainer<?> SAMBA=new GenericContainer<>(DockerImageName.parse("ghcr.io/dockur/samba:4.23.10@sha256:d8d025664cf6c39bc727309830b71475fdff83499e1eb75f16849cf2c5526cb3"))
            .withExposedPorts(445).withEnv("NAME",SHARE).withEnv("USER",USER).withEnv("PASS",PASSWORD);
    @TempDir Path temp;
    @BeforeAll static void start(){SAMBA.start();}
    @AfterAll static void stop(){SAMBA.stop();}

    private SmbStorage storage() throws Exception {return new SmbStorage(new SmbConfiguration(SAMBA.getHost(),SAMBA.getMappedPort(445),SHARE,RemotePath.of("orchestration"),USER,PASSWORD,"",Duration.ofSeconds(5),Duration.ofSeconds(15),false,false));}
    private ArchiveManifest createSource() throws Exception {
        Path root=Files.createDirectories(temp.resolve(UUID.randomUUID().toString()));Path nested=Files.createDirectories(root.resolve("sub"));
        Path unicode=Files.writeString(nested.resolve("世界.txt"),"world data");Path empty=Files.createFile(root.resolve("empty"));Files.createDirectory(root.resolve("empty-dir"));
        byte[] data=new byte[2*1024*1024+31];new Random(17).nextBytes(data);Path binary=Files.write(nested.resolve("binary.bin"),data);
        return ArchiveManifest.of(List.of(ArchiveEntry.directory(root,"world"),ArchiveEntry.directory(nested,"world/sub"),ArchiveEntry.directory(root.resolve("empty-dir"),"world/empty-dir"),ArchiveEntry.file(unicode,"world/sub/世界.txt"),ArchiveEntry.file(empty,"world/empty"),ArchiveEntry.file(binary,"world/sub/binary.bin")));
    }

    @Test void streamsBackupVerifiesRemoteAndRestoresSourceTree() throws Exception {
        ArchiveManifest manifest=createSource();Path source=manifest.entries().stream().filter(e->e.name().endsWith("binary.bin")).findFirst().orElseThrow().source().getParent().getParent();
        try(SmbStorage storage=storage()) {
            BackupService service=new BackupService(storage);RemotePath target=RemotePath.of("direct-" + UUID.randomUUID() + ".zip");Path sameNamedLocalArchive=temp.resolve(target.segments().get(0));assertFalse(Files.exists(sameNamedLocalArchive));
            BackupResult result=service.create(manifest,target,BackupOptions.defaults(),null);
            assertEquals(VerificationPolicy.SHA256,result.verification());assertTrue(storage.exists(target));
            assertEquals(result.archiveResult().archiveBytes(),storage.metadata(target).orElseThrow().size());
            assertEquals(result.sha256(),service.sha256(target),"the streamed digest includes the finalized central directory");
            assertFalse(Files.exists(sameNamedLocalArchive),"direct creation did not create a complete local ZIP");
            assertTrue(storage.list(RemotePath.of("")).stream().noneMatch(item->item.path().toString().startsWith(target.toString() + ".") && item.path().toString().endsWith(".part")));
            Path restore=temp.resolve("direct-restore");service.restore(target,restore,new RestoreOptions(false,ExtractionLimits.defaults(),temp,result.archiveResult().archiveBytes(),result.sha256()),null);
            assertTreeEquals(source,restore.resolve("world"));
        }
    }

    @Test void replicatesLocalArchiveWithoutMutatingIt() throws Exception {
        ArchiveManifest manifest=createSource();Path archive=temp.resolve("local.zip");ZipArchives.create(manifest,archive,6,null);byte[] original=Files.readAllBytes(archive);
        try(SmbStorage storage=storage()) {
            BackupResult result=new BackupService(storage).replicate(archive,RemotePath.of("replicated.zip"),BackupOptions.defaults(),null);
            assertArrayEquals(original,Files.readAllBytes(archive));Path restore=temp.resolve("replicated-restore");
            new BackupService(storage).restore(result.archive(),restore,new RestoreOptions(false,ExtractionLimits.defaults(),temp,null,result.sha256()),null);
            Path source=manifest.entries().stream().filter(e->e.name().endsWith("binary.bin")).findFirst().orElseThrow().source().getParent().getParent();assertTreeEquals(source,restore.resolve("world"));
        }
    }

    @Test void existingRemoteBackupSurvivesRejectedCollision() throws Exception {
        try(SmbStorage storage=storage()) {
            RemotePath target=RemotePath.of("collision.zip");try(var out=storage.openOutput(target)){out.write("existing".getBytes());}
            assertThrows(StorageException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),target,BackupOptions.defaults(),null));
            try(var in=storage.openInput(target)){assertArrayEquals("existing".getBytes(),in.readAllBytes());}
        }
    }

    @Test void injectedStreamFailureAgainstSambaDoesNotPublishOrDamageExistingArchive() throws Exception {
        try(SmbStorage storage=storage()) {
            RemotePath preserved=RemotePath.of("preserved-backup.zip");
            byte[] original="existing finalized archive".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try(var output=storage.openOutput(preserved,false)){output.write(original);}

            RemotePath failed=RemotePath.of("interrupted-stream.zip");
            FailingWriteStorage failureInjection=new FailingWriteStorage(storage,128*1024);
            assertThrows(IOException.class,()->new BackupService(failureInjection).create(createSource(),failed,BackupOptions.defaults(),null));

            assertFalse(storage.exists(failed));
            try(var input=storage.openInput(preserved)){assertArrayEquals(original,input.readAllBytes());}
            assertTrue(storage.list(RemotePath.of("")).stream().noneMatch(item->item.path().toString().startsWith(failed.toString()+".")&&item.path().toString().endsWith(".part")));
        }
    }

    @Test void ownershipRecordsPersistAcrossConnectionsAndNeverDeleteArchives() throws Exception {
        RemotePath archive = RemotePath.of("owned.zip");
        ManagedBackup record;
        try (SmbStorage storage = storage()) {
            BackupResult result = new BackupService(storage).create(ArchiveManifest.empty(), archive, BackupOptions.defaults(), null);
            record = new ManagedBackup("samba-test", archive, java.time.Instant.now(), result.archiveResult().archiveBytes(), result.sha256());
            new BackupOwnershipStore(storage, RemotePath.of(""), "Samba-Test").publish(record);
        }
        try (SmbStorage reopened = storage()) {
            BackupOwnershipStore owner = new BackupOwnershipStore(reopened, RemotePath.of(""), "samba-test");
            assertEquals(record, owner.read(archive).orElseThrow());
            assertEquals(List.of(record), owner.list());
            assertTrue(new BackupOwnershipStore(reopened, RemotePath.of(""), "different").list().isEmpty());
            assertThrows(Exception.class, () -> owner.publish(record));
            owner.remove(archive);
            assertTrue(reopened.exists(archive));
        }
    }

    @Test void retentionPrunesOldestRealSmbBackupAndPreservesUnmanagedFiles() throws Exception {
        try (SmbStorage storage = storage()) {
            BackupService backups = new BackupService(storage);
            BackupOwnershipStore records = new BackupOwnershipStore(storage, RemotePath.of(""), "prune");
            storage.createDirectories(RemotePath.of(""));
            try (var out = storage.openOutput(RemotePath.of("unmanaged.zip"), false)) { out.write(99); }
            List<ManagedBackup> made = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                RemotePath path = RemotePath.of("managed-" + i + ".zip");
                BackupResult published = backups.create(ArchiveManifest.empty(), path, BackupOptions.defaults(), null);
                ManagedBackup record = new ManagedBackup("prune", path, java.time.Instant.parse("2026-01-0" + i + "T00:00:00Z"), published.archiveResult().archiveBytes(), published.sha256());
                records.publish(record); made.add(record);
            }
            RemotePath incomplete = RemotePath.of("unfinished.zip.part");
            try (var out = storage.openOutput(incomplete, false)) { out.write(1); }
            RetentionResult result = new RetentionService(storage).execute(RemotePath.of(""), new RetentionPolicy("prune", 2, 0, 0), made.get(2), java.time.Instant.parse("2026-01-04T00:00:00Z"));
            assertEquals(List.of(made.get(0)), result.deleted());
            assertFalse(storage.exists(made.get(0).archive())); assertTrue(storage.exists(made.get(1).archive())); assertTrue(storage.exists(made.get(2).archive()));
            assertTrue(records.read(made.get(0).archive()).isEmpty()); assertEquals(2, records.list().size());
            assertTrue(storage.exists(RemotePath.of("unmanaged.zip"))); assertTrue(storage.exists(incomplete));
        }
    }

    @Test void crossOwnerAndCaseAliasClaimsBlockSmbPruning() throws Exception {
        try (SmbStorage storage = storage()) {
            BackupResult published = new BackupService(storage).create(ArchiveManifest.empty(), RemotePath.of("Alias.zip"), BackupOptions.defaults(), null);
            ManagedBackup own = new ManagedBackup("first", RemotePath.of("Alias.zip"), java.time.Instant.EPOCH, published.archiveResult().archiveBytes(), published.sha256());
            ManagedBackup other = new ManagedBackup("second", RemotePath.of("alias.zip"), java.time.Instant.EPOCH.plusSeconds(1), published.archiveResult().archiveBytes(), published.sha256());
            new BackupOwnershipStore(storage, RemotePath.of(""), "first").publish(own);
            new BackupOwnershipStore(storage, RemotePath.of(""), "second").publish(other);
            assertThrows(java.io.IOException.class, () -> new RetentionService(storage).execute(RemotePath.of(""), new RetentionPolicy("first", 1, 0, 0), own, java.time.Instant.now()));
            assertTrue(storage.exists(RemotePath.of("Alias.zip")));
        }
    }

    @Test void inventoryDiscoversSambaBackupsReadOnlyAfterRetentionAcrossConnections() throws Exception {
        RemotePath directory = RemotePath.of("inventory-scope");
        List<ManagedBackup> managed = new ArrayList<>();
        try (SmbStorage storage = storage()) {
            storage.createDirectories(directory);
            BackupService backups = new BackupService(storage);
            backups.create(ArchiveManifest.empty(), directory.resolve("inventory-unmanaged.zip"), BackupOptions.defaults(), null);
            BackupOwnershipStore records = new BackupOwnershipStore(storage, directory, "inventory");
            for (int i = 1; i <= 3; i++) {
                RemotePath archive = RemotePath.of("inventory-managed-" + i + ".zip");
                BackupResult published = backups.create(ArchiveManifest.empty(), directory.resolve(archive.toString()), BackupOptions.defaults(), null);
                ManagedBackup record = new ManagedBackup("inventory", archive,
                        java.time.Instant.parse("2026-04-0" + i + "T00:00:00Z"),
                        published.archiveResult().archiveBytes(), published.sha256());
                records.publish(record);
                managed.add(record);
            }
            try (var incomplete = storage.openOutput(directory.resolve("inventory-incomplete.zip.part"), false)) { incomplete.write(7); }
            RetentionResult pruned = new RetentionService(storage).execute(directory,
                    new RetentionPolicy("inventory", 2, 0, 0), managed.get(2), java.time.Instant.parse("2026-04-04T00:00:00Z"));
            assertEquals(List.of(managed.get(0)), pruned.deleted());
        }

        try (SmbStorage reopened = storage()) {
            BackupOwnershipStore records = new BackupOwnershipStore(reopened, directory, "inventory");
            List<ManagedBackup> recordsBefore = records.list();
            Map<String, String> filesBefore = remoteListing(reopened, directory);
            Map<String, String> hashesBefore = new HashMap<>();
            BackupService backups = new BackupService(reopened);
            for (String name : List.of("inventory-unmanaged.zip", "inventory-managed-2.zip", "inventory-managed-3.zip", "inventory-incomplete.zip.part"))
                hashesBefore.put(name, backups.sha256(directory.resolve(name)));

            RemoteBackupInventoryResult inventory = new RemoteBackupInventory(reopened).scan(directory);

            assertTrue(inventory.complete(), inventory.diagnostics().toString());
            assertEquals(List.of("inventory-scope/inventory-managed-3.zip", "inventory-scope/inventory-managed-2.zip", "inventory-scope/inventory-unmanaged.zip"),
                    inventory.entries().stream().map(entry -> entry.path().toString()).toList());
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, inventory.entries().get(0).status());
            assertEquals("inventory", inventory.entries().get(0).ownership().orElseThrow().ownerId());
            assertEquals(managed.get(2).completedAt(), inventory.entries().get(0).ownership().orElseThrow().completedAt());
            assertEquals(managed.get(2).sha256(), inventory.entries().get(0).ownership().orElseThrow().sha256());
            assertEquals(RemoteBackupEntry.Status.UNMANAGED, inventory.entries().get(2).status());
            assertTrue(inventory.entries().stream().allMatch(entry -> entry.integrityStatus() == RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
            assertTrue(inventory.entries().stream().noneMatch(entry -> entry.path().toString().endsWith(".part")));
            assertFalse(reopened.exists(directory.resolve(managed.get(0).archive().toString())));
            assertTrue(reopened.exists(directory.resolve("inventory-incomplete.zip.part")));
            assertEquals(recordsBefore, records.list());
            assertEquals(filesBefore, remoteListing(reopened, directory));
            for (Map.Entry<String, String> before : hashesBefore.entrySet())
                assertEquals(before.getValue(), backups.sha256(directory.resolve(before.getKey())), before.getKey());

            RemoteBackupEntry surviving = inventory.entries().get(0);
            RemoteBackupVerificationResult verified = new RemoteBackupVerifier(reopened).verify(directory, surviving);
            assertEquals(RemoteBackupVerificationResult.Status.VERIFIED, verified.status(), verified.detail().orElse(""));
            assertEquals(managed.get(2).size(), verified.actualStreamedSizeBytes().getAsLong());
            assertEquals(managed.get(2).sha256(), verified.actualSha256().orElseThrow());
            assertEquals(recordsBefore, records.list());
            assertEquals(filesBefore, remoteListing(reopened, directory));
            for (Map.Entry<String, String> before : hashesBefore.entrySet())
                assertEquals(before.getValue(), backups.sha256(directory.resolve(before.getKey())), before.getKey());

            RemoteBackupEntry unmanaged = inventory.entries().get(2);
            assertEquals(RemoteBackupVerificationResult.Status.UNMANAGED_ARCHIVE,
                    new RemoteBackupVerifier(reopened).verify(directory, unmanaged).status());
            for (Map.Entry<String, String> before : hashesBefore.entrySet())
                assertEquals(before.getValue(), backups.sha256(directory.resolve(before.getKey())), before.getKey());

            ManagedBackup staleRecord = new ManagedBackup("inventory", RemotePath.of("inventory-missing.zip"),
                    java.time.Instant.parse("2026-04-05T00:00:00Z"), 4, "ab".repeat(32));
            records.publish(staleRecord);
            RemoteBackupInventoryResult withMissing = new RemoteBackupInventory(reopened).scan(directory);
            RemoteBackupEntry missing = withMissing.entries().stream()
                    .filter(entry -> entry.path().equals(directory.resolve("inventory-missing.zip"))).findFirst().orElseThrow();
            assertEquals(RemoteBackupVerificationResult.Status.ARCHIVE_MISSING,
                    new RemoteBackupVerifier(reopened).verify(directory, missing).status());
            assertEquals(staleRecord, records.read(staleRecord.archive()).orElseThrow());

            RemotePath mismatch = managed.get(1).archive();
            try (var output = reopened.openOutput(directory.resolve(mismatch.toString()), true)) { output.write(new byte[]{1, 2, 3}); }
            var inconsistent = new RemoteBackupInventory(reopened).scan(directory);
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MISMATCH,
                    inconsistent.entries().stream().filter(entry -> entry.path().equals(directory.resolve(mismatch.toString()))).findFirst().orElseThrow().status());

            RemotePath sameSize = directory.resolve(managed.get(2).archive().toString());
            byte[] replacement = new byte[Math.toIntExact(managed.get(2).size())];
            Arrays.fill(replacement, (byte) 0x5a);
            try (var output = reopened.openOutput(sameSize, true)) { output.write(replacement); }
            RemoteBackupEntry sizeMatch = new RemoteBackupInventory(reopened).scan(directory).entries().stream()
                    .filter(entry -> entry.path().equals(sameSize)).findFirst().orElseThrow();
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, sizeMatch.status());
            Map<String, String> beforeVerification = remoteListing(reopened, directory);
            List<ManagedBackup> ownershipBeforeVerification = records.list();
            RemoteBackupVerificationResult mismatchResult = new RemoteBackupVerifier(reopened).verify(directory, sizeMatch);
            assertEquals(RemoteBackupVerificationResult.Status.DIGEST_MISMATCH, mismatchResult.status());
            assertEquals(managed.get(2).size(), mismatchResult.actualStreamedSizeBytes().getAsLong());
            assertNotEquals(managed.get(2).sha256(), mismatchResult.actualSha256().orElseThrow());
            assertEquals(beforeVerification, remoteListing(reopened, directory));
            assertEquals(ownershipBeforeVerification, records.list());
        }
    }

    @Test void downloadsAndRestoresManagedSambaBackupThatSurvivedRetention() throws Exception {
        RemotePath directory = RemotePath.of("download-survivor-" + UUID.randomUUID());
        String marker = "restored-from-remote-survivor";
        Path markerSource = Files.writeString(temp.resolve("download-marker.txt"), marker);
        ArchiveManifest manifest = ArchiveManifest.of(List.of(ArchiveEntry.file(markerSource, "world/marker.txt")));
        List<ManagedBackup> made = new ArrayList<>();
        try (SmbStorage storage = storage()) {
            storage.createDirectories(directory);
            BackupService backups = new BackupService(storage);
            backups.create(manifest, directory.resolve("unmanaged-before-retention.zip"), BackupOptions.defaults(), null);
            BackupOwnershipStore records = new BackupOwnershipStore(storage, directory, "download-test");
            for (int i = 1; i <= 3; i++) {
                RemotePath archive = RemotePath.of("survivor-" + i + ".zip");
                BackupResult published = backups.create(manifest, directory.resolve(archive.toString()), BackupOptions.defaults(), null);
                ManagedBackup record = new ManagedBackup("download-test", archive,
                        java.time.Instant.parse("2026-05-0" + i + "T00:00:00Z"),
                        published.archiveResult().archiveBytes(), published.sha256());
                records.publish(record);
                made.add(record);
            }
            RetentionResult retention = new RetentionService(storage).execute(directory,
                    new RetentionPolicy("download-test", 2, 0, 0), made.get(2), java.time.Instant.parse("2026-05-04T00:00:00Z"));
            assertEquals(List.of(made.get(0)), retention.deleted());
            assertFalse(storage.exists(directory.resolve(made.get(0).archive().toString())));
            assertTrue(records.read(made.get(0).archive()).isEmpty());
            assertTrue(storage.exists(directory.resolve("unmanaged-before-retention.zip")));
        }

        try (SmbStorage reopened = storage()) {
            BackupOwnershipStore records = new BackupOwnershipStore(reopened, directory, "download-test");
            RemoteBackupInventoryResult inventory = new RemoteBackupInventory(reopened).scan(directory);
            assertTrue(inventory.complete(), inventory.diagnostics().toString());
            RemoteBackupEntry selected = inventory.entries().stream()
                    .filter(entry -> entry.path().equals(directory.resolve(made.get(2).archive().toString())))
                    .findFirst().orElseThrow();
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, selected.status());
            assertEquals(RemoteBackupEntry.Status.UNMANAGED, inventory.entries().stream()
                    .filter(entry -> entry.path().equals(directory.resolve("unmanaged-before-retention.zip")))
                    .findFirst().orElseThrow().status());
            Map<String, String> remoteFilesBefore = remoteListing(reopened, directory);
            List<ManagedBackup> ownerRecordsBefore = records.list();
            Map<String, String> remoteHashesBefore = new HashMap<>();
            BackupService backups = new BackupService(reopened);
            for (FileMetadata entry : reopened.list(directory))
                if (!entry.directory() && entry.path().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    remoteHashesBefore.put(entry.path().toString(), backups.sha256(entry.path()));

            Path localDirectory = Files.createDirectory(temp.resolve("downloaded-survivor"));
            RemoteBackupDownloadResult downloaded = new RemoteBackupDownloader(reopened).download(directory, selected, localDirectory);
            assertEquals(RemoteBackupDownloadResult.Status.DOWNLOADED, downloaded.status(), downloaded.detail().orElse(""));
            assertEquals(made.get(2).size(), Files.size(downloaded.localArchive().orElseThrow()));
            assertEquals(made.get(2).sha256(), hashHex(Files.readAllBytes(downloaded.localArchive().orElseThrow())));
            assertEquals(made.get(2).sha256(), downloaded.actualSha256().orElseThrow());

            Path restored = Files.createDirectory(temp.resolve("restored-downloaded-survivor"));
            com.trickshotmlg.ftbbackupssmb.archival.ZipArchives.extract(downloaded.localArchive().orElseThrow(), restored,
                    false, com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults(), null);
            assertEquals(marker, Files.readString(restored.resolve("world/marker.txt")));

            assertEquals(remoteFilesBefore, remoteListing(reopened, directory));
            assertEquals(ownerRecordsBefore, records.list());
            for (Map.Entry<String, String> before : remoteHashesBefore.entrySet())
                assertEquals(before.getValue(), backups.sha256(RemotePath.of(before.getKey())));

            RemotePath replacePath = directory.resolve(made.get(1).archive().toString());
            byte[] replacement = new byte[Math.toIntExact(made.get(1).size())];
            Arrays.fill(replacement, (byte) 0x43);
            try (var output = reopened.openOutput(replacePath, true)) { output.write(replacement); }
            RemoteBackupEntry sameSizeSelection = new RemoteBackupInventory(reopened).scan(directory).entries().stream()
                    .filter(entry -> entry.path().equals(replacePath)).findFirst().orElseThrow();
            assertEquals(RemoteBackupEntry.Status.MANAGED_SIZE_MATCH, sameSizeSelection.status());
            Map<String, String> beforeFailure = remoteListing(reopened, directory);
            List<ManagedBackup> recordsBeforeFailure = records.list();
            Path failedDestination = Files.createDirectory(temp.resolve("failed-download"));
            RemoteBackupDownloadResult failed = new RemoteBackupDownloader(reopened).download(directory, sameSizeSelection, failedDestination);
            assertEquals(RemoteBackupDownloadResult.Status.DIGEST_MISMATCH, failed.status());
            assertTrue(localFiles(failedDestination).isEmpty());
            assertEquals(beforeFailure, remoteListing(reopened, directory));
            assertEquals(recordsBeforeFailure, records.list());

            RemoteBackupDownloadResult unmanaged = new RemoteBackupDownloader(reopened).download(directory,
                    inventory.entries().stream().filter(entry -> entry.path().equals(directory.resolve("unmanaged-before-retention.zip"))).findFirst().orElseThrow(),
                    Files.createDirectory(temp.resolve("unmanaged-download")));
            assertEquals(RemoteBackupDownloadResult.Status.UNMANAGED_ARCHIVE, unmanaged.status());
        }
    }

    private static Map<String, String> remoteListing(Storage storage, RemotePath directory) throws Exception {
        Map<String, String> listing = new TreeMap<>();
        for (FileMetadata entry : storage.list(directory))
            listing.put(entry.path().toString(), entry.directory() + ":" + entry.size());
        return listing;
    }

    private static void assertTreeEquals(Path source,Path restored)throws Exception {
        try(var walk=Files.walk(source)) {
            for(Path path:walk.toList()) {Path rel=source.relativize(path),actual=restored.resolve(rel.toString());assertTrue(Files.exists(actual),rel.toString());
                if(Files.isRegularFile(path))assertArrayEquals(hash(Files.readAllBytes(path)),hash(Files.readAllBytes(actual)),rel.toString());
                else assertTrue(Files.isDirectory(actual),rel.toString());}
        }
    }
    private static byte[] hash(byte[] bytes)throws Exception{return MessageDigest.getInstance("SHA-256").digest(bytes);}
    private static String hashHex(byte[] bytes)throws Exception{return java.util.HexFormat.of().formatHex(hash(bytes));}
    private static List<String> localFiles(Path directory)throws Exception {try(var files=Files.list(directory)){return files.map(path->path.getFileName().toString()).sorted().toList();}}

    private static final class FailingWriteStorage implements Storage {
        private final Storage delegate;
        private final long failureAfter;
        FailingWriteStorage(Storage delegate,long failureAfter){this.delegate=delegate;this.failureAfter=failureAfter;}
        @Override public java.io.InputStream openInput(RemotePath path)throws StorageException{return delegate.openInput(path);}
        @Override public OutputStream openOutput(RemotePath path)throws StorageException{return openOutput(path,false);}
        @Override public OutputStream openOutput(RemotePath path,boolean overwrite)throws StorageException {
            OutputStream output=delegate.openOutput(path,overwrite);
            if(!path.toString().endsWith(".part"))return output;
            return new FilterOutputStream(output) {
                private long written;
                @Override public void write(int value)throws IOException {
                    if(written>=failureAfter)throw new IOException("injected remote stream failure");
                    out.write(value);written++;
                }
                @Override public void write(byte[] bytes,int offset,int length)throws IOException {
                    long allowed=failureAfter-written;
                    if(length>allowed) {
                        if(allowed>0){out.write(bytes,offset,(int)allowed);written+=allowed;}
                        throw new IOException("injected remote stream failure");
                    }
                    out.write(bytes,offset,length);written+=length;
                }
            };
        }
        @Override public boolean exists(RemotePath path)throws StorageException{return delegate.exists(path);}
        @Override public Optional<FileMetadata> metadata(RemotePath path)throws StorageException{return delegate.metadata(path);}
        @Override public List<FileMetadata> list(RemotePath path)throws StorageException{return delegate.list(path);}
        @Override public void createDirectories(RemotePath path)throws StorageException{delegate.createDirectories(path);}
        @Override public void delete(RemotePath path)throws StorageException{delegate.delete(path);}
        @Override public void move(RemotePath source,RemotePath target)throws StorageException{delegate.move(source,target);}
        @Override public void move(RemotePath source,RemotePath target,boolean overwrite)throws StorageException{delegate.move(source,target,overwrite);}
        @Override public void close()throws StorageException{delegate.close();}
    }
}
