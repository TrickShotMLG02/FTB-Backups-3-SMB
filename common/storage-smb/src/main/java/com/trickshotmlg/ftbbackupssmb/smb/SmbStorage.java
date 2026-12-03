package com.trickshotmlg.ftbbackupssmb.smb;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.msfscc.FileAttributes;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static java.util.EnumSet.of;
import static com.hierynomus.msdtyp.AccessMask.*;
import static com.hierynomus.mssmb2.SMB2ShareAccess.ALL;
import static com.hierynomus.mssmb2.SMB2CreateDisposition.*;
import static com.hierynomus.mssmb2.SMB2CreateOptions.*;
import static com.hierynomus.msfscc.FileAttributes.*;

/** SMB2/3 storage session. Not thread-safe; streams must be closed before this storage. */
public final class SmbStorage implements Storage {
    private final SmbConfiguration config;
    private final SMBClient client;
    private final Connection connection;
    private final Session session;
    private final DiskShare share;
    private boolean closed;

    public SmbStorage(SmbConfiguration config) throws StorageException {
        this.config = Objects.requireNonNull(config);
        var smbConfig = SmbConfig.builder()
                .withSigningRequired(config.signingRequired())
                .withEncryptData(config.encryptionRequired())
                .withTimeout(config.readTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .withSoTimeout(config.readTimeout().toMillis(), TimeUnit.MILLISECONDS).build();
        SMBClient c = new SMBClient(smbConfig); Connection conn = null; Session sess = null;
        try {
            conn = c.connect(config.host(), config.port());
            sess = conn.authenticate(new AuthenticationContext(config.username(), config.password().toCharArray(), config.domain()));
            this.share = (DiskShare) sess.connectShare(config.share());
            this.client = c; this.connection = conn; this.session = sess;
            if (!config.directory().isRoot()) createDirectories(config.directory());
        } catch (Exception e) {
            closeQuietly(sess); closeQuietly(conn); closeQuietly(c);
            throw new StorageException("Unable to establish SMB storage connection", e);
        }
    }

    private static void closeQuietly(AutoCloseable closeable) { if (closeable != null) try { closeable.close(); } catch (Exception ignored) { } }
    private void checkOpen() throws StorageException { if (closed) throw new StorageException("Storage is closed"); }
    private String path(RemotePath p) {
        Objects.requireNonNull(p); if (p.isRoot()) return config.directory().toString().replace('/', '\\');
        String base = config.directory().toString();
        return (base.isEmpty() ? "" : base + "\\") + p.toString().replace('/', '\\');
    }
    @Override public InputStream openInput(RemotePath p) throws StorageException {
        checkOpen();
        try { File f=share.openFile(path(p), of(FILE_READ_DATA, FILE_READ_ATTRIBUTES), null, ALL, FILE_OPEN, null);
            return new FilterInputStream(f.getInputStream()) { @Override public void close() throws IOException { try { super.close(); } finally { f.close(); } } };
        } catch (Exception e) { throw new StorageException("Unable to open remote file", e); }
    }
    @Override public OutputStream openOutput(RemotePath p) throws StorageException {
        checkOpen();
        try { File f=share.openFile(path(p), of(FILE_WRITE_DATA, FILE_WRITE_ATTRIBUTES, FILE_READ_ATTRIBUTES, SYNCHRONIZE), of(FILE_ATTRIBUTE_NORMAL), ALL, FILE_OVERWRITE_IF, null);
            return new FilterOutputStream(f.getOutputStream()) { @Override public void close() throws IOException { try { super.close(); } finally { f.close(); } } };
        } catch (Exception e) { throw new StorageException("Unable to open remote output", e); }
    }
    @Override public boolean exists(RemotePath p) throws StorageException { return metadata(p).isPresent(); }
    @Override public Optional<FileMetadata> metadata(RemotePath p) throws StorageException {
        checkOpen(); if (p.isRoot()) return Optional.of(new FileMetadata(p,true,-1,null));
        try { var info=share.getFileInformation(path(p)); long size=info.getStandardInformation().getEndOfFile();
            long attrs=info.getBasicInformation().getFileAttributes();
            return Optional.of(new FileMetadata(p, (attrs & 0x10) != 0, size, info.getBasicInformation().getLastWriteTime().toInstant()));
        } catch (Exception e) { return Optional.empty(); }
    }
    @Override public List<FileMetadata> list(RemotePath p) throws StorageException {
        checkOpen(); try { List<FileMetadata> out=new ArrayList<>(); for (var item:share.list(path(p))) {
            String name=item.getFileName(); if (name.equals(".")||name.equals("..")) continue;
            RemotePath child=RemotePath.of(p.isRoot()?name:p+"/"+name); out.add(new FileMetadata(child,false,item.getEndOfFile(),null)); }
            return List.copyOf(out);
        } catch (Exception e) { throw new StorageException("Unable to list remote directory",e); }
    }
    @Override public void createDirectories(RemotePath p) throws StorageException { checkOpen(); String cur=config.directory().toString();
        try { for(String s:p.segments()) { cur=cur.isEmpty()?s:cur+"\\"+s; if(!share.folderExists(cur)) share.mkdir(cur); } }
        catch(Exception e){throw new StorageException("Unable to create remote directory",e);} }
    @Override public void delete(RemotePath p) throws StorageException { checkOpen(); try { if(share.folderExists(path(p))) share.rmdir(path(p),false); else share.rm(path(p)); } catch(Exception e){throw new StorageException("Unable to delete remote path",e);} }
    @Override public void move(RemotePath s, RemotePath t) throws StorageException { checkOpen(); if(exists(t)) throw new StorageException("Destination already exists");
        try(File f=share.openFile(path(s),of(FILE_WRITE_ATTRIBUTES),null,ALL,FILE_OPEN,null)){f.rename(path(t),false);} catch(Exception e){throw new StorageException("Unable to move remote file",e);} }
    @Override public void close() throws StorageException { if(closed)return; closed=true; Exception failure=null;
        try { share.close(); } catch(Exception e){failure=e;} try{session.close();}catch(Exception e){if(failure==null)failure=e;}
        try{connection.close();}catch(Exception e){if(failure==null)failure=e;} try{client.close();}catch(Exception e){if(failure==null)failure=e;}
        if(failure!=null)throw new StorageException("Unable to close SMB storage",failure); }
}
