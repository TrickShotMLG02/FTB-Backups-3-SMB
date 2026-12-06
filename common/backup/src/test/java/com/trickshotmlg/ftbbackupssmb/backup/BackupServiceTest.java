package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.*;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BackupServiceTest {
    @TempDir Path temp;
    private ArchiveManifest manifest() throws Exception {
        Path root=Files.createDirectories(temp.resolve("source")); Path nested=Files.createDirectories(root.resolve("sub"));
        Path text=Files.writeString(nested.resolve("世界.txt"),"data"); Path empty=Files.createFile(root.resolve("empty"));
        Path emptyDir=Files.createDirectory(root.resolve("empty-dir")); byte[] bytes=new byte[400_000];new Random(6).nextBytes(bytes);Path binary=Files.write(nested.resolve("bytes.bin"),bytes);
        return ArchiveManifest.of(List.of(ArchiveEntry.directory(root,"world"),ArchiveEntry.directory(nested,"world/sub"),ArchiveEntry.directory(emptyDir,"world/empty-dir"),ArchiveEntry.file(text,"world/sub/世界.txt"),ArchiveEntry.file(empty,"world/empty"),ArchiveEntry.file(binary,"world/sub/bytes.bin")));
    }
    @Test void streamsDirectBackupAndRestoresVerifiedTree() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));BackupService service=new BackupService(storage);
        RemotePath finalPath=RemotePath.of("daily/one.zip");List<BackupProgress> events=new ArrayList<>();
        BackupResult backup=service.create(manifest(),finalPath,BackupOptions.defaults(),events::add);
        assertEquals(VerificationPolicy.SHA256,backup.verification());assertNotNull(backup.sha256());assertTrue(storage.exists(finalPath));
        assertTrue(storage.files().stream().noneMatch(n->n.endsWith(".part")));
        try(InputStream in=storage.openInput(finalPath)){assertNotNull(new java.util.zip.ZipInputStream(in).getNextEntry());}
        Path restored=temp.resolve("restored");RestoreResult result=service.restore(finalPath,restored,new RestoreOptions(false,ExtractionLimits.defaults(),temp,null,backup.sha256()),null);
        assertEquals(backup.sha256(),result.sha256());assertEquals(3,result.archive().files());
        assertArrayEquals(hash(Files.readAllBytes(temp.resolve("source/sub/bytes.bin"))),hash(Files.readAllBytes(restored.resolve("world/sub/bytes.bin"))));
        assertTrue(Files.isDirectory(restored.resolve("world/empty-dir")));assertFalse(events.isEmpty());
    }
    @Test void directCreationUsesConfiguredCompressionAndReportsFinalizedZipBytes() throws Exception {
        Path source=Files.write(temp.resolve("compressible.bin"),new byte[1024*1024]);
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(source,"extra/data.bin")));
        TestStorage storage=new TestStorage(temp.resolve("compression-remote"));BackupService service=new BackupService(storage);
        List<BackupProgress> events=new ArrayList<>();
        BackupResult none=service.create(manifest,RemotePath.of("level-0.zip"),new BackupOptions(0,VerificationPolicy.SHA256,ExtractionLimits.defaults()),events::add);
        BackupResult best=service.create(manifest,RemotePath.of("level-9.zip"),new BackupOptions(9,VerificationPolicy.SHA256,ExtractionLimits.defaults()),null);

        assertTrue(best.archiveResult().archiveBytes()<none.archiveResult().archiveBytes(),"the selected compression level is passed to the ZIP writer");
        for(BackupResult result:List.of(none,best)) {
            assertEquals(result.archiveResult().archiveBytes(),storage.metadata(result.archive()).orElseThrow().size());
            assertEquals(result.sha256(),digest(storage.content(result.archive())),"the digest covers the finalized ZIP including its central directory");
        }
        assertTrue(events.stream().anyMatch(event->event.stage()==BackupProgress.Stage.ARCHIVING));
        assertTrue(events.stream().anyMatch(event->event.stage()==BackupProgress.Stage.VERIFYING));
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void replicatesValidatedLocalArchiveWithoutChangingSource() throws Exception {
        ArchiveManifest manifest=manifest();Path archive=temp.resolve("local.zip");ArchiveResult original=ZipArchives.create(manifest,archive,6,null);byte[] before=Files.readAllBytes(archive);
        TestStorage storage=new TestStorage(temp.resolve("remote"));BackupResult result=new BackupService(storage).replicate(archive,RemotePath.of("copy.zip"),BackupOptions.defaults(),null);
        assertEquals(original.archiveBytes(),result.archiveResult().archiveBytes());assertArrayEquals(before,Files.readAllBytes(archive));
        assertEquals(result.sha256(),digest(storage.content(RemotePath.of("copy.zip"))));
    }
    @Test void finalNameCollisionDoesNotReplaceExistingBackup() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));RemotePath path=RemotePath.of("same.zip");storage.write(path,"old".getBytes());
        assertThrows(StorageException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),path,BackupOptions.defaults(),null));
        assertArrayEquals("old".getBytes(),storage.content(path));
    }
    @Test void failedTemporaryOutputInitializationCleansOnlyTheOwnedPath() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("open-failure"));storage.failOpenAfterCreate=true;
        assertThrows(StorageException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("failed.zip"),BackupOptions.defaults(),null));
        assertNotNull(storage.lastOpenedPath);
        assertFalse(storage.exists(storage.lastOpenedPath),"a file created before stream initialization failed is cleaned");
        assertFalse(storage.exists(RemotePath.of("failed.zip")));

        TestStorage collision=new TestStorage(temp.resolve("open-collision"));collision.failOpenWithCollision=true;
        assertThrows(StorageException.class,()->new BackupService(collision).create(ArchiveManifest.empty(),RemotePath.of("failed.zip"),BackupOptions.defaults(),null));
        assertArrayEquals("pre-existing temporary resource".getBytes(),collision.content(collision.lastOpenedPath),
                "an explicit no-overwrite collision must never be cleaned as though it belonged to this operation");
    }
    @Test void missingSourceFailsWithoutPublishingAndCleansTemporaryArchive() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("source-failure"));
        Path missing=temp.resolve("does-not-exist");
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(missing,"world/missing.dat")));
        assertThrows(IOException.class,()->new BackupService(storage).create(manifest,RemotePath.of("source-failure.zip"),BackupOptions.defaults(),null));
        assertFalse(storage.exists(RemotePath.of("source-failure.zip")));
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void streamedLimitViolationDoesNotPublishAndCleansOnlyItsOwnStage() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("limit-violation"));
        RemotePath existing=RemotePath.of("prior.zip"),unrelatedStage=RemotePath.of("unrelated.part");
        storage.write(existing,"previous archive".getBytes());storage.write(unrelatedStage,"unrelated stage".getBytes());
        Path tooLarge=Files.write(temp.resolve("too-large-source"),new byte[5]);
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(tooLarge,"world/data.bin")));
        IOException failure=assertThrows(IOException.class,()->new BackupService(storage).create(manifest,RemotePath.of("limited.zip"),
                new BackupOptions(6,VerificationPolicy.SHA256,new ExtractionLimits(1,4,10)),null));
        assertTrue(failure.getMessage().contains("entry uncompressed byte limit"));
        assertFalse(storage.exists(RemotePath.of("limited.zip")));
        assertArrayEquals("previous archive".getBytes(),storage.content(existing));
        assertArrayEquals("unrelated stage".getBytes(),storage.content(unrelatedStage));
        assertEquals(List.of("prior.zip","unrelated.part"),storage.files().stream().sorted().toList());
    }

    @Test void excessiveManifestIsRejectedBeforeRemoteNamespaceCreation() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("entry-limit-preflight"));
        Path one=Files.writeString(temp.resolve("entry-one"),"1"),two=Files.writeString(temp.resolve("entry-two"),"2");
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(one,"one"),ArchiveEntry.file(two,"two")));
        assertThrows(IOException.class,()->new BackupService(storage).create(manifest,RemotePath.of("new/backup.zip"),
                new BackupOptions(6,VerificationPolicy.SHA256,new ExtractionLimits(1,10,10)),null));
        assertFalse(Files.exists(storage.root.resolve("new")),"entry count is rejected before remote directories or staging are created");
        assertTrue(storage.files().isEmpty());
    }

    @Test void cleanupFailureIsSuppressedOnPrimaryArchiveLimitViolation() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("limit-cleanup-failure"));storage.failDelete=true;
        Path source=Files.write(temp.resolve("limit-cleanup-source"),new byte[5]);
        IOException failure=assertThrows(IOException.class,()->new BackupService(storage).create(
                ArchiveManifest.of(List.of(ArchiveEntry.file(source,"large.bin"))),RemotePath.of("limit-cleanup.zip"),
                new BackupOptions(6,VerificationPolicy.SHA256,new ExtractionLimits(1,4,10)),null));
        assertTrue(failure.getMessage().contains("entry uncompressed byte limit"));
        assertTrue(failure.getSuppressed().length>0);
        assertFalse(storage.exists(RemotePath.of("limit-cleanup.zip")));
    }
    @Test void interruptedRemoteWriteRestoresInterruptStatusAndCleansTemporaryArchive() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("interrupted-write"));storage.interruptOnWrite=true;
        try {
            assertThrows(InterruptedIOException.class,()->new BackupService(storage).create(manifest(),RemotePath.of("interrupted.zip"),BackupOptions.defaults(),null));
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(storage.exists(RemotePath.of("interrupted.zip")));
            assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
        } finally { Thread.interrupted(); }
    }
    @Test void verificationInputCloseFailurePreventsFinalization() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("read-close-failure"));storage.failInputClose=true;
        assertThrows(IOException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("read-close.zip"),BackupOptions.defaults(),null));
        assertFalse(storage.exists(RemotePath.of("read-close.zip")));
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void centralDirectoryWriteFailureDoesNotPublishAndCleansTemporaryArchive() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("zip-finalization-failure"));storage.failWriteAfterBytes=8;
        assertThrows(IOException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("zip-finish.zip"),BackupOptions.defaults(),null));
        assertFalse(storage.exists(RemotePath.of("zip-finish.zip")));
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void temporaryMetadataFailurePreventsFinalizationAndCleansPartFile() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("metadata-failure"));storage.failTemporaryMetadataOnce=true;
        assertThrows(StorageException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("metadata.zip"),BackupOptions.defaults(),null));
        assertFalse(storage.exists(RemotePath.of("metadata.zip")));
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void uncertainFinalMoveFailureDoesNotDeletePossiblePublishedArchive() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("uncertain-move"));storage.moveThenFail=true;
        RemotePath target=RemotePath.of("uncertain.zip");
        assertThrows(StorageException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),target,BackupOptions.defaults(),null));
        assertTrue(storage.exists(target),"the backend may have completed the move before reporting failure");
        Path copy=Files.write(temp.resolve("uncertain-copy.zip"),storage.content(target));
        assertEquals(0,ZipArchives.validate(copy,ExtractionLimits.defaults()).files());
        assertTrue(storage.files().stream().noneMatch(name->name.endsWith(".part")));
    }
    @Test void failedWriteAndRenameCleanOnlyTemporaryRemoteFiles() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));RemotePath finalPath=RemotePath.of("safe.zip");storage.write(finalPath,"keep".getBytes());
        storage.failClose=true;assertThrows(IOException.class,()->new BackupService(storage).create(manifest(),RemotePath.of("failed.zip"),BackupOptions.defaults(),null));
        assertArrayEquals("keep".getBytes(),storage.content(finalPath));assertTrue(storage.files().stream().noneMatch(n->n.endsWith(".part")));
        storage.failClose=false;storage.failMove=true;assertThrows(IOException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("move.zip"),BackupOptions.defaults(),null));
        assertFalse(storage.exists(RemotePath.of("move.zip")));assertTrue(storage.files().stream().noneMatch(n->n.endsWith(".part")));
    }
    @Test void restorationRejectsCorruptArchiveBeforeCreatingDestinationFiles() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));storage.write(RemotePath.of("bad.zip"),new byte[]{1,2,3});Path destination=temp.resolve("dest");
        assertThrows(IOException.class,()->new BackupService(storage).restore(RemotePath.of("bad.zip"),destination,RestoreOptions.defaults(),null));
        assertFalse(Files.exists(destination.resolve("world")));
    }
    @Test void checksumMismatchAndProgressFailuresLeaveNoPublishedBackup() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));BackupService service=new BackupService(storage);
        assertThrows(IOException.class,()->service.create(ArchiveManifest.empty(),RemotePath.of("mismatch.zip"),new BackupOptions(6,VerificationPolicy.SHA256,ExtractionLimits.defaults()),p->{if(p.stage()==BackupProgress.Stage.VERIFYING)storage.corruptNextRead=true;}));
        assertFalse(storage.exists(RemotePath.of("mismatch.zip")));assertTrue(storage.files().stream().noneMatch(n->n.endsWith(".part")));
        assertThrows(IllegalStateException.class,()->service.create(ArchiveManifest.empty(),RemotePath.of("callback.zip"),BackupOptions.defaults(),p->{throw new IllegalStateException("callback");}));
        assertFalse(storage.exists(RemotePath.of("callback.zip")));
    }
    @Test void sizePolicyAndRestorationChecksumMismatchAreExplicit() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));BackupResult result=new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("size.zip"),new BackupOptions(6,VerificationPolicy.SIZE,ExtractionLimits.defaults()),null);
        assertNull(result.sha256());assertEquals(VerificationPolicy.SIZE,result.verification());
        Path destination=Files.createDirectory(temp.resolve("preserve"));Files.writeString(destination.resolve("keep"),"unchanged");
        assertThrows(IOException.class,()->new BackupService(storage).restore(result.archive(),destination,new RestoreOptions(true,ExtractionLimits.defaults(),temp,null,"0".repeat(64)),null));
        assertEquals("unchanged",Files.readString(destination.resolve("keep")));
    }
    @Test void cleanupFailureIsSuppressedOnThePrimaryUploadFailure() throws Exception {
        TestStorage storage=new TestStorage(temp.resolve("remote"));storage.failClose=true;storage.failDelete=true;
        IOException failure=assertThrows(IOException.class,()->new BackupService(storage).create(ArchiveManifest.empty(),RemotePath.of("cleanup.zip"),BackupOptions.defaults(),null));
        assertTrue(failure.getSuppressed().length>0);
    }
    private static byte[] hash(byte[] bytes)throws Exception{return MessageDigest.getInstance("SHA-256").digest(bytes);}
    private static String digest(byte[] bytes)throws Exception{return HexFormat.of().formatHex(hash(bytes));}

    static class TestStorage implements Storage {
        final Path root;boolean failClose,failMove,failDelete,corruptNextRead,failOpenAfterCreate,failOpenWithCollision,interruptOnWrite,failInputClose,failTemporaryMetadataOnce,moveThenFail;long failWriteAfterBytes=-1;RemotePath lastOpenedPath;TestStorage(Path root)throws IOException{this.root=root;Files.createDirectories(root);}
        Path resolve(RemotePath p){Path out=root;for(String s:p.segments())out=out.resolve(s);return out;}
        List<String> files()throws IOException{try(var walk=Files.walk(root)){return walk.filter(Files::isRegularFile).map(root::relativize).map(Path::toString).toList();}}
        byte[] content(RemotePath p)throws IOException{return Files.readAllBytes(resolve(p));}void write(RemotePath p,byte[] b)throws IOException{Files.createDirectories(resolve(p).getParent());Files.write(resolve(p),b);}
        public InputStream openInput(RemotePath p)throws StorageException{try{InputStream in=Files.newInputStream(resolve(p));if(corruptNextRead){corruptNextRead=false;in=new FilterInputStream(in){boolean changed;public int read(byte[] b,int o,int l)throws IOException{int n=super.read(b,o,l);if(!changed&&n>0){b[o]^=1;changed=true;}return n;}};}if(failInputClose){InputStream source=in;in=new FilterInputStream(source){public void close()throws IOException{super.close();throw new IOException("input close failed");}};}return in;}catch(IOException e){throw new StorageException(StorageException.Kind.NOT_FOUND,"missing",e);}}
        public OutputStream openOutput(RemotePath p)throws StorageException{return openOutput(p,false);}
        public OutputStream openOutput(RemotePath p,boolean overwrite)throws StorageException{lastOpenedPath=p;Path f=resolve(p);try{Files.createDirectories(f.getParent());
            if(failOpenAfterCreate){Files.write(f,new byte[]{1},StandardOpenOption.CREATE_NEW);throw new StorageException(StorageException.Kind.OTHER,"stream initialization failed",null);}
            if(failOpenWithCollision){Files.writeString(f,"pre-existing temporary resource",StandardOpenOption.CREATE_NEW);throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"temporary path collision",null);}
            OutputStream out=Files.newOutputStream(f,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);return new FilterOutputStream(out){long written;public void write(int b)throws IOException{if(interruptOnWrite)throw new InterruptedIOException("interrupted write");if(failWriteAfterBytes>=0&&written>=failWriteAfterBytes)throw new IOException("write failed");out.write(b);written++;}public void write(byte[] b,int off,int len)throws IOException{if(interruptOnWrite)throw new InterruptedIOException("interrupted write");if(failWriteAfterBytes>=0&&written+len>failWriteAfterBytes){int allowed=(int)Math.max(0,failWriteAfterBytes-written);if(allowed>0){out.write(b,off,allowed);written+=allowed;}throw new IOException("write failed");}out.write(b,off,len);written+=len;}public void close()throws IOException{super.close();if(failClose)throw new IOException("close failed");}};}catch(StorageException e){throw e;}catch(IOException e){throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"output open failed",e);}}
        public boolean exists(RemotePath p)throws StorageException{return Files.exists(resolve(p));}
        public Optional<FileMetadata> metadata(RemotePath p)throws StorageException{if(failTemporaryMetadataOnce&&p.toString().endsWith(".part")){failTemporaryMetadataOnce=false;throw new StorageException("temporary metadata failure");}Path f=resolve(p);try{return Files.exists(f)?Optional.of(new FileMetadata(p,Files.isDirectory(f),Files.isDirectory(f)?-1:Files.size(f),Files.getLastModifiedTime(f).toInstant())):Optional.empty();}catch(IOException e){throw new StorageException("metadata",e);}}
        public List<FileMetadata> list(RemotePath p)throws StorageException{try(var stream=Files.list(resolve(p))){return stream.map(f->new FileMetadata(p.resolve(f.getFileName().toString()),Files.isDirectory(f),Files.isDirectory(f)?-1:size(f),Instant.EPOCH)).toList();}catch(IOException e){throw new StorageException("list",e);}}
        private long size(Path p){try{return Files.size(p);}catch(IOException e){return -1;}}
        public void createDirectories(RemotePath p)throws StorageException{try{Files.createDirectories(resolve(p));}catch(IOException e){throw new StorageException("mkdir",e);}}
        public void delete(RemotePath p)throws StorageException{if(failDelete)throw new StorageException("delete failed");try{Files.deleteIfExists(resolve(p));}catch(IOException e){throw new StorageException("delete",e);}}
        public void move(RemotePath a,RemotePath b)throws StorageException{move(a,b,false);}
        public void move(RemotePath a,RemotePath b,boolean overwrite)throws StorageException{if(failMove){failMove=false;throw new StorageException("move failure");}try{if(overwrite)Files.move(resolve(a),resolve(b),StandardCopyOption.REPLACE_EXISTING);else Files.move(resolve(a),resolve(b));if(moveThenFail){moveThenFail=false;throw new StorageException("move response lost after server-side rename");}}catch(StorageException e){throw e;}catch(IOException e){throw new StorageException("move",e);}}
        public void close(){}
    }
}
