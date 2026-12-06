package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.*;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Consumer;

/**
 * Synchronous backup orchestration. The supplied storage is borrowed and never closed by this service.
 * Each operation owns and closes only the streams and temporary files it creates. Concurrent use is
 * supported only to the extent that the supplied storage implementation supports it.
 */
public final class BackupService {
    private static final int BUFFER=64*1024;
    private final Storage storage;

    public BackupService(Storage storage){this.storage=Objects.requireNonNull(storage);}

    /**
     * Creates a ZIP directly on remote storage and publishes it only after stream close and verification.
     * The destination must be a file path and is never overwritten. On failure, this operation removes only
     * its own temporary file where possible. If a final move fails after the server performed it, remote
     * publication may be uncertain; the destination is never removed during cleanup.
     *
     * <p>SHA-256 verification rereads the complete remote archive, adding one archive-sized download.
     * Progress callbacks run synchronously; a callback exception aborts the operation.</p>
     *
     * @param manifest explicit archive contents
     * @param destination final remote archive path
     * @param options compression and verification policy
     * @param progress optional synchronous progress listener
     * @return details for the published archive
     * @throws IOException if archiving, remote transfer, verification or publication fails
     */
    public BackupResult create(ArchiveManifest manifest,RemotePath destination,BackupOptions options,Consumer<BackupProgress> progress)throws IOException {
        Objects.requireNonNull(manifest);Objects.requireNonNull(options);validateDestination(destination);
        // Reject an excessive explicit ZIP manifest before creating a remote namespace or staging file.
        ZipArchives.validateCreationManifest(manifest,options.validationLimits());
        RemotePath parent=parent(destination);storage.createDirectories(parent);
        if(storage.exists(destination))throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"Backup destination already exists",null);
        RemotePath temporary=temporary(destination); MessageDigest digest=digest(); ArchiveResult archiveResult=null; boolean opened=false,published=false; Exception primary=null;
        try {
            OutputStream openedStream;
            try {
                openedStream=storage.openOutput(temporary,false);
                opened=true;
            } catch(IOException|RuntimeException openFailure) {
                // A backend may create the unique temporary file before stream initialization fails.
                // Preserve an existing path when the no-overwrite open explicitly reports a collision.
                if(!(openFailure instanceof StorageException storageFailure)
                        || storageFailure.kind()!=StorageException.Kind.ALREADY_EXISTS) {
                    cleanupTemporary(temporary,openFailure);
                }
                throw openFailure;
            }
            try(OutputStream remote=openedStream) {
                OutputStream checked=options.verification()==VerificationPolicy.SHA256?new DigestOutputStream(remote,digest):remote;
                archiveResult=ZipArchives.create(manifest,checked,options.compressionLevel(),options.validationLimits(),
                        p->notify(progress,new BackupProgress(BackupProgress.Stage.ARCHIVING,p,p.bytesProcessed(),p.bytesTotal())));
            }
            String checksum=options.verification()==VerificationPolicy.SHA256?hex(digest.digest()):null;
            verifyRemote(temporary,archiveResult.archiveBytes(),options.verification(),checksum,progress);
            notify(progress,new BackupProgress(BackupProgress.Stage.FINALIZING,null,archiveResult.archiveBytes(),archiveResult.archiveBytes()));
            storage.move(temporary,destination,false); published=true;
            return new BackupResult(destination,archiveResult,options.verification(),checksum);
        } catch(IOException|RuntimeException e){restoreInterruptStatus(e);primary=e;throw e;}
        finally { if(opened&&!published)cleanupTemporary(temporary,primary); }
    }

    /**
     * Validates and streams an existing local ZIP to remote storage; the source archive is never modified.
     * The caller must not modify the source while this method is running. The destination is never
     * overwritten, and only this operation's temporary remote file is eligible for cleanup.
     *
     * @param localArchive seekable ZIP archive to validate and replicate
     * @param destination final remote archive path
     * @param options validation and remote verification policy
     * @param progress optional synchronous progress listener
     * @return details for the published archive
     * @throws IOException if validation, transfer, verification or publication fails
     */
    public BackupResult replicate(Path localArchive,RemotePath destination,BackupOptions options,Consumer<BackupProgress> progress)throws IOException {
        Objects.requireNonNull(localArchive);Objects.requireNonNull(options);validateDestination(destination);
        ArchiveResult validation=ZipArchives.validate(localArchive,options.validationLimits());
        RemotePath parent=parent(destination);storage.createDirectories(parent);
        if(storage.exists(destination))throw new StorageException(StorageException.Kind.ALREADY_EXISTS,"Backup destination already exists",null);
        RemotePath temporary=temporary(destination); MessageDigest digest=digest(); boolean opened=false,published=false; Exception primary=null;
        try {
            try(InputStream local=Files.newInputStream(localArchive);OutputStream remote=storage.openOutput(temporary,false)) {
                opened=true; InputStream source=options.verification()==VerificationPolicy.SHA256?new DigestInputStream(local,digest):local;
                byte[] buffer=new byte[BUFFER];long copied=0;int n;
                while((n=source.read(buffer))!=-1){remote.write(buffer,0,n);copied=Math.addExact(copied,n);notify(progress,new BackupProgress(BackupProgress.Stage.UPLOADING,null,copied,validation.archiveBytes()));}
                if(copied!=validation.archiveBytes())throw new IOException("Local archive changed while it was being uploaded");
            }
            String checksum=options.verification()==VerificationPolicy.SHA256?hex(digest.digest()):null;
            verifyRemote(temporary,validation.archiveBytes(),options.verification(),checksum,progress);
            notify(progress,new BackupProgress(BackupProgress.Stage.FINALIZING,null,validation.archiveBytes(),validation.archiveBytes()));
            storage.move(temporary,destination,false);published=true;
            return new BackupResult(destination,validation,options.verification(),checksum);
        } catch(IOException|RuntimeException e){restoreInterruptStatus(e);primary=e;throw e;}
        finally {if(opened&&!published)cleanupTemporary(temporary,primary);}
    }

    /**
     * Downloads to a local temporary archive, verifies and validates it, then extracts it.
     * The temporary archive is deleted on success or failure. Extraction prevents archive path traversal,
     * but restoration of multiple files is not transactional: files restored before a later failure remain.
     * The storage instance remains open for its caller to reuse.
     *
     * @param archive remote ZIP path
     * @param destination local extraction directory
     * @param options expected digest/size, overwrite behavior, limits and temporary directory
     * @param progress optional synchronous progress listener
     * @return details after the complete archive has been validated and extracted
     * @throws IOException if download, verification, validation or extraction fails
     */
    public RestoreResult restore(RemotePath archive,Path destination,RestoreOptions options,Consumer<BackupProgress> progress)throws IOException {
        Objects.requireNonNull(destination);Objects.requireNonNull(options);Objects.requireNonNull(archive);
        Path temp=options.temporaryDirectory()==null?Files.createTempFile("ftb-backup-restore-",".zip"):Files.createTempFile(options.temporaryDirectory(),"ftb-backup-restore-",".zip");
        Exception primary=null;
        try {
            MessageDigest digest=digest();long downloaded=0;byte[] buffer=new byte[BUFFER];
            try(InputStream remote=storage.openInput(archive);OutputStream local=Files.newOutputStream(temp,StandardOpenOption.TRUNCATE_EXISTING)) {
                int n;while((n=remote.read(buffer))!=-1){local.write(buffer,0,n);digest.update(buffer,0,n);downloaded=Math.addExact(downloaded,n);notify(progress,new BackupProgress(BackupProgress.Stage.DOWNLOADING,null,downloaded,-1));}
            }
            if(options.expectedArchiveSize()!=null&&options.expectedArchiveSize()!=downloaded)throw new IOException("Downloaded archive size does not match expected size");
            String checksum=hex(digest.digest());if(options.expectedSha256()!=null&&!checksum.equalsIgnoreCase(options.expectedSha256()))throw new IOException("Downloaded archive checksum does not match expected value");
            notify(progress,new BackupProgress(BackupProgress.Stage.VALIDATING,null,downloaded,downloaded));
            ArchiveResult verified=ZipArchives.validate(temp,options.limits());
            notify(progress,new BackupProgress(BackupProgress.Stage.RESTORING,null,0,verified.uncompressedBytes()));
            ArchiveResult restored=ZipArchives.extract(temp,destination,options.overwrite(),options.limits(),p->notify(progress,new BackupProgress(BackupProgress.Stage.RESTORING,p,p.bytesProcessed(),p.bytesTotal())));
            return new RestoreResult(restored,downloaded,checksum);
        } catch(IOException|RuntimeException e){primary=e;throw e;}
        finally {try{Files.deleteIfExists(temp);}catch(IOException cleanup){if(primary!=null)primary.addSuppressed(cleanup);else throw cleanup;}}
    }

    private void verifyRemote(RemotePath path,long expected,VerificationPolicy policy,String expectedHash,Consumer<BackupProgress> progress)throws IOException {
        if(policy==VerificationPolicy.NONE)return;
        FileMetadata metadata=storage.metadata(path).orElseThrow(()->new StorageException(StorageException.Kind.NOT_FOUND,"Temporary backup disappeared",null));
        if(metadata.directory())throw new IOException("Temporary backup is not a file");
        if(metadata.size()!=expected)throw new IOException("Remote backup size mismatch");
        if(policy==VerificationPolicy.SHA256){notify(progress,new BackupProgress(BackupProgress.Stage.VERIFYING,null,0,expected));
            RemoteFileDigest actual=RemoteFileDigest.calculate(storage,path,read->notify(progress,new BackupProgress(BackupProgress.Stage.VERIFYING,null,read,expected)));
            if(actual.bytesRead()!=expected||!actual.sha256().equals(expectedHash))throw new IOException("Remote backup SHA-256 verification failed");
        }
    }
    private void cleanupTemporary(RemotePath temp,Exception primary)throws IOException {
        try{if(storage.exists(temp))storage.delete(temp);}catch(Exception cleanup){if(primary!=null)primary.addSuppressed(cleanup);else if(cleanup instanceof IOException io)throw io;else throw cleanup;}
    }
    private static void validateDestination(RemotePath path){Objects.requireNonNull(path);if(path.isRoot()||path.segments().get(path.segments().size()-1).endsWith(".part"))throw new IllegalArgumentException("Invalid completed backup path");}
    private static RemotePath parent(RemotePath path){return path.parent().orElseGet(()->RemotePath.of(""));}
    private static RemotePath temporary(RemotePath finalPath){List<String> segments=new ArrayList<>(finalPath.parent().map(RemotePath::segments).orElse(List.of()));segments.add(finalPath.segments().get(finalPath.segments().size()-1)+"."+UUID.randomUUID()+".part");return RemotePath.of(String.join("/",segments));}
    private static MessageDigest digest(){try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}}
    private static void restoreInterruptStatus(Throwable failure){
        for(Throwable cause=failure;cause!=null;cause=cause.getCause()) {
            if(cause instanceof InterruptedException||cause instanceof InterruptedIOException){Thread.currentThread().interrupt();return;}
        }
    }
    private static String hex(byte[] bytes){return HexFormat.of().formatHex(bytes);}
    private static void notify(Consumer<BackupProgress> listener,BackupProgress progress){if(listener!=null)listener.accept(progress);}

    /** Streams a remote file through SHA-256 without buffering it in memory. */
    public String sha256(RemotePath path) throws IOException {
        return RemoteFileDigest.calculate(storage, path).sha256();
    }
}
