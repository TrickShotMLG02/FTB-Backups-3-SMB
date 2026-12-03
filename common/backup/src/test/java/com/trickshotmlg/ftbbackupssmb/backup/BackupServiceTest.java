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

    static final class TestStorage implements Storage {
        final Path root;boolean failClose,failMove,failDelete,corruptNextRead;TestStorage(Path root)throws IOException{this.root=root;Files.createDirectories(root);}
        Path resolve(RemotePath p){Path out=root;for(String s:p.segments())out=out.resolve(s);return out;}
        List<String> files()throws IOException{try(var walk=Files.walk(root)){return walk.filter(Files::isRegularFile).map(root::relativize).map(Path::toString).toList();}}
        byte[] content(RemotePath p)throws IOException{return Files.readAllBytes(resolve(p));}void write(RemotePath p,byte[] b)throws IOException{Files.createDirectories(resolve(p).getParent());Files.write(resolve(p),b);}
        public InputStream openInput(RemotePath p)throws StorageException{try{InputStream in=Files.newInputStream(resolve(p));if(corruptNextRead){corruptNextRead=false;return new FilterInputStream(in){boolean changed;public int read(byte[] b,int o,int l)throws IOException{int n=super.read(b,o,l);if(!changed&&n>0){b[o]^=1;changed=true;}return n;}};}return in;}catch(IOException e){throw new StorageException(StorageException.Kind.NOT_FOUND,"missing",e);}}
        public OutputStream openOutput(RemotePath p)throws StorageException{return openOutput(p,false);}
        public OutputStream openOutput(RemotePath p,boolean overwrite)throws StorageException{Path f=resolve(p);try{Files.createDirectories(f.getParent());OutputStream out=Files.newOutputStream(f,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);return new FilterOutputStream(out){public void close()throws IOException{super.close();if(failClose)throw new IOException("close failed");}};}catch(IOException e){throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"output open failed",e);}}
        public boolean exists(RemotePath p)throws StorageException{return Files.exists(resolve(p));}
        public Optional<FileMetadata> metadata(RemotePath p)throws StorageException{Path f=resolve(p);try{return Files.exists(f)?Optional.of(new FileMetadata(p,Files.isDirectory(f),Files.isDirectory(f)?-1:Files.size(f),Files.getLastModifiedTime(f).toInstant())):Optional.empty();}catch(IOException e){throw new StorageException("metadata",e);}}
        public List<FileMetadata> list(RemotePath p)throws StorageException{try(var stream=Files.list(resolve(p))){return stream.map(f->new FileMetadata(p.resolve(f.getFileName().toString()),Files.isDirectory(f),Files.isDirectory(f)?-1:size(f),Instant.EPOCH)).toList();}catch(IOException e){throw new StorageException("list",e);}}
        private long size(Path p){try{return Files.size(p);}catch(IOException e){return -1;}}
        public void createDirectories(RemotePath p)throws StorageException{try{Files.createDirectories(resolve(p));}catch(IOException e){throw new StorageException("mkdir",e);}}
        public void delete(RemotePath p)throws StorageException{if(failDelete)throw new StorageException("delete failed");try{Files.deleteIfExists(resolve(p));}catch(IOException e){throw new StorageException("delete",e);}}
        public void move(RemotePath a,RemotePath b)throws StorageException{move(a,b,false);}
        public void move(RemotePath a,RemotePath b,boolean overwrite)throws StorageException{if(failMove){failMove=false;throw new StorageException("move failure");}try{if(overwrite)Files.move(resolve(a),resolve(b),StandardCopyOption.REPLACE_EXISTING);else Files.move(resolve(a),resolve(b));}catch(IOException e){throw new StorageException("move",e);}}
        public void close(){}
    }
}
