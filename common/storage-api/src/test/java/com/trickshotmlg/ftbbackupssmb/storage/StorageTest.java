package com.trickshotmlg.ftbbackupssmb.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageTest {
    @TempDir Path temp;

    @Test void uploadsAndDownloadsBinaryDataAndHonorsOverwrite() throws Exception {
        MemoryStorage storage=new MemoryStorage();
        byte[] content=new byte[128*1024+13]; new Random(9).nextBytes(content);
        Path source=temp.resolve("src"); Files.write(source,content);
        RemotePath remote=RemotePath.of("archive.bin"); storage.upload(source,remote);
        assertArrayEquals(content,storage.files.get(remote.toString()));
        assertThrows(StorageException.class,()->storage.upload(source,remote));
        storage.upload(source,remote,true);
        Path target=temp.resolve("download"); Files.writeString(target,"old"); storage.download(remote,target);
        assertArrayEquals(content,Files.readAllBytes(target));
        try(var files=Files.list(temp)){assertEquals(0,files.filter(p->p.getFileName().toString().startsWith(".smb-download-")).count());}
    }

    @Test void failedDownloadPreservesExistingDestinationAndCleansTemporaryFile() throws Exception {
        MemoryStorage storage=new MemoryStorage(); storage.failRead=true;
        Path target=temp.resolve("saved"); Files.writeString(target,"keep");
        assertThrows(StorageException.class,()->storage.download(RemotePath.of("remote"),target));
        assertEquals("keep",Files.readString(target));
        try(var files=Files.list(temp)){assertEquals(1,files.count());}
    }

    @Test void localSourceFailureDoesNotOpenRemoteOutput() {
        MemoryStorage storage=new MemoryStorage();
        assertThrows(StorageException.class,()->storage.upload(temp.resolve("absent"),RemotePath.of("x")));
        assertEquals(0,storage.outputsOpened);
    }

    private static final class MemoryStorage implements Storage {
        final Map<String,byte[]> files=new HashMap<>(); int outputsOpened; boolean failRead;
        public InputStream openInput(RemotePath p) throws StorageException {
            if(failRead) return new InputStream(){public int read() throws IOException{throw new IOException("failed");}};
            byte[] data=files.get(p.toString()); if(data==null)throw new StorageException(StorageException.Kind.NOT_FOUND,"missing",null); return new ByteArrayInputStream(data);
        }
        public OutputStream openOutput(RemotePath p)throws StorageException{return openOutput(p,false);}
        public OutputStream openOutput(RemotePath p,boolean overwrite)throws StorageException{
            if(!overwrite&&files.containsKey(p.toString()))throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"exists",null);
            outputsOpened++; return new ByteArrayOutputStream(){@Override public void close()throws IOException{super.close();files.put(p.toString(),toByteArray());}};
        }
        public boolean exists(RemotePath p){return files.containsKey(p.toString());}
        public Optional<FileMetadata> metadata(RemotePath p){return Optional.empty();}
        public List<FileMetadata> list(RemotePath p){return List.of();} public void createDirectories(RemotePath p){}
        public void delete(RemotePath p){} public void move(RemotePath a,RemotePath b){} public void move(RemotePath a,RemotePath b,boolean o){}
        public void close(){}
    }
}
