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
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.mserref.NtStatus;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.msfscc.FileAttributes;
import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import javax.net.SocketFactory;
import java.net.Socket;
import java.net.InetSocketAddress;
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
                // These sessions are short-lived. SMBJ's directory lease cache keeps directory handles
                // until connection teardown, after the share has already closed, producing failed closes.
                .withDirectoryLeasingEnabled(false)
                .withTimeout(config.readTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .withSoTimeout(config.readTimeout().toMillis(), TimeUnit.MILLISECONDS)
                .withSocketFactory(new TimedSocketFactory(config.connectTimeout().toMillis())).build();
        SMBClient c = new SMBClient(smbConfig); Connection conn = null; Session sess = null;
        try {
            conn = c.connect(config.host(), config.port());
            sess = conn.authenticate(new AuthenticationContext(config.username(), config.password().toCharArray(), config.domain()));
            this.share = (DiskShare) sess.connectShare(config.share());
            this.client = c; this.connection = conn; this.session = sess;
            if (!config.directory().isRoot()) createConfiguredDirectory();
        } catch (Exception e) {
            closeSuppressing(sess,e); closeSuppressing(conn,e); closeSuppressing(c,e);
            throw failure("establish connection", e);
        }
    }

    private static void closeSuppressing(AutoCloseable closeable, Exception primary) { if (closeable != null) try { closeable.close(); } catch (Exception cleanup) { primary.addSuppressed(cleanup); } }
    private static final class TimedSocketFactory extends SocketFactory {
        private final long timeoutMillis;
        TimedSocketFactory(long timeoutMillis) { this.timeoutMillis=timeoutMillis; }
        @Override public Socket createSocket(String host,int port) throws IOException { Socket socket=new Socket(); socket.connect(new InetSocketAddress(host,port),Math.toIntExact(Math.min(timeoutMillis,Integer.MAX_VALUE))); return socket; }
        @Override public Socket createSocket() { return new Socket(); }
        @Override public Socket createSocket(String host,int port,java.net.InetAddress local,int localPort) throws IOException { Socket socket=new Socket(); socket.bind(new InetSocketAddress(local,localPort)); socket.connect(new InetSocketAddress(host,port),Math.toIntExact(Math.min(timeoutMillis,Integer.MAX_VALUE))); return socket; }
        @Override public Socket createSocket(java.net.InetAddress host,int port) throws IOException { return createSocket(host.getHostAddress(),port); }
        @Override public Socket createSocket(java.net.InetAddress host,int port,java.net.InetAddress local,int localPort) throws IOException { return createSocket(host.getHostAddress(),port,local,localPort); }
    }
    private void checkOpen() throws StorageException { if (closed) throw new StorageException("Storage is closed"); }
    static StorageException failure(String action, Exception e) {
        StorageException.Kind kind=StorageException.Kind.OTHER;
        if(e instanceof java.net.SocketTimeoutException) kind=StorageException.Kind.TIMEOUT;
        else if(e instanceof java.net.ConnectException || e instanceof java.net.UnknownHostException || e instanceof java.io.IOException) kind=StorageException.Kind.CONNECTION_FAILED;
        if(e instanceof SMBApiException smb) {
            long status=smb.getStatus().getValue();
            if(status==NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.getValue() || status==NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.getValue()) kind=StorageException.Kind.NOT_FOUND;
            else if(status==NtStatus.STATUS_OBJECT_NAME_COLLISION.getValue()) kind=StorageException.Kind.ALREADY_EXISTS;
            else if(status==NtStatus.STATUS_ACCESS_DENIED.getValue()) kind=StorageException.Kind.PERMISSION_DENIED;
            else if(status==NtStatus.STATUS_LOGON_FAILURE.getValue()) kind=StorageException.Kind.AUTHENTICATION_FAILED;
            else if(status==NtStatus.STATUS_NOT_A_DIRECTORY.getValue() || status==NtStatus.STATUS_FILE_IS_A_DIRECTORY.getValue()) kind=StorageException.Kind.INVALID_OPERATION;
        }
        return new StorageException(kind, "SMB operation failed: "+action, e);
    }
    private String path(RemotePath p) {
        Objects.requireNonNull(p); if (p.isRoot()) return config.directory().toString().replace('/', '\\');
        for(String segment:p.segments()) if(segment.endsWith(".") || segment.endsWith(" ") || segment.matches("(?i)CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]")) throw new IllegalArgumentException("Invalid SMB path component");
        String base = config.directory().toString();
        return (base.isEmpty() ? "" : base + "\\") + p.toString().replace('/', '\\');
    }
    @Override public InputStream openInput(RemotePath p) throws StorageException {
        checkOpen();
        try { File f=share.openFile(path(p), of(FILE_READ_DATA, FILE_READ_ATTRIBUTES), null, ALL, FILE_OPEN, null);
            return managedInputStream(f, f::getInputStream);
        } catch (Exception e) { throw failure("open input",e); }
    }
    @Override public OutputStream openOutput(RemotePath p) throws StorageException { return openOutput(p,false); }
    @Override public OutputStream openOutput(RemotePath p, boolean overwrite) throws StorageException {
        checkOpen();
        try { File f=share.openFile(path(p), of(FILE_WRITE_DATA, FILE_WRITE_ATTRIBUTES, FILE_READ_ATTRIBUTES, SYNCHRONIZE), of(FILE_ATTRIBUTE_NORMAL), ALL, overwrite?FILE_OVERWRITE_IF:FILE_CREATE, null);
            return managedOutputStream(f, f::getOutputStream);
        } catch (Exception e) { throw failure("open output",e); }
    }

    @FunctionalInterface interface InputStreamOpener { InputStream open() throws Exception; }
    @FunctionalInterface interface OutputStreamOpener { OutputStream open() throws Exception; }

    static InputStream managedInputStream(AutoCloseable handle, InputStreamOpener opener) throws Exception {
        final InputStream input;
        try { input=opener.open(); }
        catch (Exception failure) { closeSuppressing(handle,failure); throw failure; }
        return new FilterInputStream(input) {
            @Override public void close() throws IOException {
                IOException primary=null;
                try { super.close(); } catch(IOException failure) { primary=failure; }
                try { handle.close(); } catch(Exception failure) {
                    if(primary==null) primary=new IOException("Unable to close SMB file handle",failure);
                    else primary.addSuppressed(failure);
                }
                if(primary!=null) throw primary;
            }
        };
    }

    static OutputStream managedOutputStream(AutoCloseable handle, OutputStreamOpener opener) throws Exception {
        final OutputStream output;
        try { output=opener.open(); }
        catch (Exception failure) { closeSuppressing(handle,failure); throw failure; }
        return new FilterOutputStream(output) {
            @Override public void close() throws IOException {
                IOException primary=null;
                try { super.close(); } catch(IOException failure) { primary=failure; }
                try { handle.close(); } catch(Exception failure) {
                    if(primary==null) primary=new IOException("Unable to close SMB file handle",failure);
                    else primary.addSuppressed(failure);
                }
                if(primary!=null) throw primary;
            }
        };
    }
    @Override public boolean exists(RemotePath p) throws StorageException { return metadata(p).isPresent(); }
    @Override public Optional<FileMetadata> metadata(RemotePath p) throws StorageException {
        checkOpen(); if (p.isRoot()) return Optional.of(new FileMetadata(p,true,-1,null));
        try { var info=share.getFileInformation(path(p)); long size=info.getStandardInformation().getEndOfFile();
            long attrs=info.getBasicInformation().getFileAttributes();
            return Optional.of(new FileMetadata(p, (attrs & 0x10) != 0, size, info.getBasicInformation().getLastWriteTime().toInstant()));
        } catch (Exception e) { if(e instanceof SMBApiException smb && (smb.getStatusCode()==NtStatus.STATUS_OBJECT_NAME_NOT_FOUND.getValue() || smb.getStatusCode()==NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.getValue())) return Optional.empty(); throw failure("read metadata",e); }
    }
    @Override public List<FileMetadata> list(RemotePath p) throws StorageException {
        checkOpen(); try { List<FileMetadata> out=new ArrayList<>(); for (var item:share.list(path(p))) {
            String name=item.getFileName(); if (name.equals(".")||name.equals("..")) continue;
            RemotePath child=RemotePath.of(p.isRoot()?name:p+"/"+name);
            boolean directory=(item.getFileAttributes() & FILE_ATTRIBUTE_DIRECTORY.getValue())!=0;
            out.add(new FileMetadata(child,directory,item.getEndOfFile(),null)); }
            return List.copyOf(out);
        } catch (Exception e) { throw failure("list directory",e); }
    }
    @Override public void createDirectories(RemotePath p) throws StorageException { checkOpen(); String cur=config.directory().toString();
        try { for(String s:p.segments()) { cur=cur.isEmpty()?s:cur+"\\"+s; if(!share.folderExists(cur)) share.mkdir(cur); } }
        catch(Exception e){throw failure("create directories",e);} }
    private void createConfiguredDirectory() throws StorageException {
        String current="";
        try { for(String segment:config.directory().segments()) { current=current.isEmpty()?segment:current+"\\"+segment; if(!share.folderExists(current)) share.mkdir(current); } }
        catch(Exception e) { throw failure("create configured directory",e); }
    }
    @Override public void delete(RemotePath p) throws StorageException { checkOpen(); if(p.isRoot()) throw new StorageException(StorageException.Kind.INVALID_OPERATION,"Cannot delete the storage root",null); try { if(share.folderExists(path(p))) share.rmdir(path(p),false); else share.rm(path(p)); } catch(Exception e){throw failure("delete path",e);} }
    @Override public void move(RemotePath s, RemotePath t) throws StorageException { move(s,t,false); }
    @Override public void move(RemotePath s, RemotePath t, boolean overwrite) throws StorageException { checkOpen(); if(s.isRoot()||t.isRoot()) throw new StorageException(StorageException.Kind.INVALID_OPERATION,"Cannot move the storage root",null);
        try(File f=share.openFile(path(s),of(FILE_WRITE_ATTRIBUTES),null,ALL,FILE_OPEN,null)){f.rename(path(t),overwrite);} catch(Exception e){throw failure("move path",e);} }
    @Override public void close() throws StorageException { if(closed)return; closed=true; Exception failure=null;
        try { share.close(); } catch(Exception e){failure=e;} try{session.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        try{connection.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);} try{client.close();}catch(Exception e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(failure!=null)throw new StorageException("Unable to close SMB storage",failure); }
}
