package com.trickshotmlg.ftbbackupssmb.archival;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.*;

/** Streaming ZIP creation, extraction and local archive validation. Caller-provided streams remain open. */
public final class ZipArchives {
    private static final int BUFFER=64*1024;
    private ZipArchives() { }

    /** Writes a finalized UTF-8 ZIP to {@code output}; source links are rejected and streams are not closed. */
    public static ArchiveResult create(ArchiveManifest manifest,OutputStream output,int compressionLevel,Consumer<ArchiveProgress> progress) throws IOException {
        return create(manifest,output,compressionLevel,ExtractionLimits.defaults(),progress);
    }

    /** Writes a ZIP while enforcing the same actual-entry and uncompressed-byte limits as recovery. */
    public static ArchiveResult create(ArchiveManifest manifest,OutputStream output,int compressionLevel,
                                       ExtractionLimits limits,Consumer<ArchiveProgress> progress) throws IOException {
        Objects.requireNonNull(manifest); Objects.requireNonNull(output); Objects.requireNonNull(limits);
        validateCreationManifest(manifest,limits);
        if(compressionLevel<Deflater.DEFAULT_COMPRESSION || compressionLevel>Deflater.BEST_COMPRESSION)throw new IllegalArgumentException("Compression level must be -1 or between 0 and 9");
        CountingOutputStream counted=new CountingOutputStream(output);
        long files=0,dirs=0,bytes=0; long total=estimateTotalBytes(manifest);
        byte[] buffer=new byte[BUFFER];
        try(ZipOutputStream zip=new ZipOutputStream(new NonClosingOutputStream(counted))) {
            zip.setLevel(compressionLevel);
            for(ArchiveEntry e:manifest.entries()) {
                if(Files.isSymbolicLink(e.source()))throw new IOException("Symbolic link source is not archived: "+e.source());
                BasicFileAttributes attrs=Files.readAttributes(e.source(),BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(e.type()==ArchiveEntry.Type.FILE&&!attrs.isRegularFile())throw new IOException("Archive source is not a regular file: "+e.source());
                if(e.type()==ArchiveEntry.Type.DIRECTORY&&!attrs.isDirectory())throw new IOException("Archive source is not a directory: "+e.source());
                String name=e.name().replace('\\','/')+(e.type()==ArchiveEntry.Type.DIRECTORY?"/":"");
                ZipEntry ze=new ZipEntry(name); ze.setTime(attrs.lastModifiedTime().toMillis()); zip.putNextEntry(ze);
                if(e.type()==ArchiveEntry.Type.FILE) {
                    long entryBytes=0;
                    try(InputStream in=Files.newInputStream(e.source(),LinkOption.NOFOLLOW_LINKS)) {
                        int n;
                        while((n=in.read(buffer))!=-1) {
                            if(exceedsLimit(entryBytes,n,limits.maxEntryBytes()))
                                throw new ArchiveLimitException("Archive entry uncompressed byte limit exceeded (maximum "+limits.maxEntryBytes()+" bytes)");
                            if(exceedsLimit(bytes,n,limits.maxTotalBytes()))
                                throw new ArchiveLimitException("Archive total uncompressed byte limit exceeded (maximum "+limits.maxTotalBytes()+" bytes)");
                            zip.write(buffer,0,n);
                            entryBytes+=n;
                            bytes+=n;
                        }
                    }
                    files++;
                } else dirs++;
                zip.closeEntry(); notify(progress,new ArchiveProgress(name,files+dirs,manifest.entries().size(),bytes,total));
                }
            zip.finish(); zip.flush();
        }
        return new ArchiveResult(files,dirs,bytes,counted.count);
    }

    public static ArchiveResult create(ArchiveManifest manifest,Path archive,int level,Consumer<ArchiveProgress> progress) throws IOException {
        return create(manifest,archive,level,ExtractionLimits.defaults(),progress);
    }

    public static ArchiveResult create(ArchiveManifest manifest,Path archive,int level,ExtractionLimits limits,
                                       Consumer<ArchiveProgress> progress) throws IOException {
        validateCreationManifest(manifest,limits);
        try(OutputStream out=Files.newOutputStream(archive,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            return create(manifest,out,level,limits,progress);
        }
    }

    /** Rejects an over-count manifest before a caller creates archive staging. */
    public static void validateCreationManifest(ArchiveManifest manifest,ExtractionLimits limits) throws IOException {
        Objects.requireNonNull(manifest); Objects.requireNonNull(limits);
        if(manifest.entries().size()>limits.maxEntries())
            throw new ArchiveLimitException("Archive entry limit exceeded (maximum "+limits.maxEntries()+" ZIP entries)");
    }

    static boolean exceedsLimit(long current,long increment,long maximum) {
        return current<0 || increment<0 || current>maximum || increment>maximum-current;
    }

    private static long estimateTotalBytes(ArchiveManifest manifest) {
        long total=0;
        for(ArchiveEntry entry:manifest.entries()) if(entry.type()==ArchiveEntry.Type.FILE) {
            try {
                long size=Files.size(entry.source());
                if(size<0 || exceedsLimit(total,size,Long.MAX_VALUE)) return -1;
                total+=size;
            } catch(IOException | SecurityException ignored) {
                return -1;
            }
        }
        return total;
    }

    /**
     * Extracts entries without following existing destination links. The caller retains the input stream.
     * Stream ZIP APIs cannot inspect the central directory, so this method checks local records and CRCs only.
     * Prior completed entries remain if any later entry or progress callback fails. Filesystem races are not locked.
     */
    public static ArchiveResult extract(InputStream input,Path destination,boolean overwrite,ExtractionLimits limits,Consumer<ArchiveProgress> progress) throws IOException {
        Objects.requireNonNull(input); Objects.requireNonNull(destination); Objects.requireNonNull(limits);
        Path root=destination.toAbsolutePath().normalize(); createSafeDirectories(root);
        Set<String> names=new HashSet<>(); Map<String,ArchiveEntry.Type> types=new HashMap<>(); long entries=0,files=0,dirs=0,total=0; byte[] buffer=new byte[BUFFER];
        ZipInputStream zip=new ZipInputStream(new NonClosingInputStream(input)); ZipEntry entry;
        while((entry=zip.getNextEntry())!=null) {
            if(++entries>limits.maxEntries())throw new IOException("Archive entry limit exceeded");
            String raw=entry.getName(); List<String> parts;
            try{parts=ArchivePaths.validate(raw.endsWith("/")?raw.substring(0,raw.length()-1):raw);}catch(IllegalArgumentException ex){throw new IOException("Unsafe ZIP entry path",ex);}
            String key=String.join("/",parts); if(!names.add(key))throw new IOException("Duplicate ZIP entry: "+key);
            ArchiveEntry.Type type=entry.isDirectory()||raw.endsWith("/")?ArchiveEntry.Type.DIRECTORY:ArchiveEntry.Type.FILE;
            checkConflict(types,key,type); types.put(key,type);
            Path target=ArchivePaths.resolveContained(root,key); checkNoLinks(root,target);
            if(type==ArchiveEntry.Type.DIRECTORY){createSafeDirectories(target);dirs++; zip.closeEntry();notify(progress,new ArchiveProgress(raw,entries,-1,total,-1));continue;}
            Path parent=target.getParent(); createSafeDirectories(parent);
            if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)&&!overwrite)throw new FileAlreadyExistsException(target.toString());
            Path temp=Files.createTempFile(parent,".zip-restore-",".tmp"); long entryBytes=0;
            try(OutputStream out=Files.newOutputStream(temp,StandardOpenOption.TRUNCATE_EXISTING)) {
                int n; while((n=zip.read(buffer))!=-1){entryBytes=Math.addExact(entryBytes,n);total=Math.addExact(total,n);if(entryBytes>limits.maxEntryBytes()||total>limits.maxTotalBytes())throw new IOException("Archive extraction byte limit exceeded");out.write(buffer,0,n);}
            } catch(Exception failure){try{Files.deleteIfExists(temp);}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
            try { if(overwrite)Files.move(temp,target,StandardCopyOption.REPLACE_EXISTING);else Files.move(temp,target); }
            catch(Exception failure){try{Files.deleteIfExists(temp);}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
            if(entry.getTime()>=0)Files.setLastModifiedTime(target,FileTime.fromMillis(entry.getTime()));
            files++; notify(progress,new ArchiveProgress(raw,entries,-1,total,-1)); zip.closeEntry();
        }
        return new ArchiveResult(files,dirs,total,-1);
    }

    public static ArchiveResult extract(Path archive,Path destination,boolean overwrite,ExtractionLimits limits,Consumer<ArchiveProgress> progress) throws IOException {
        validate(archive,limits);
        try(InputStream in=Files.newInputStream(archive)){return extract(in,destination,overwrite,limits,progress);}
    }

    /**
     * Restoration-specific extraction that rejects archive entries targeting protected source files or a protected
     * operation directory before writing destination files. Existing local archive paths may be included even when
     * they are currently absent, protecting against an archive appearing during preparation.
     */
    public static ArchiveResult extractRestorationArchive(Path archive,Path destination,boolean overwrite,
            ExtractionLimits limits,Consumer<ArchiveProgress> progress,Collection<Path> protectedFiles,
            Path protectedDirectory) throws IOException {
        Objects.requireNonNull(protectedFiles);
        validate(archive,limits,destination,protectedFiles,protectedDirectory);
        try(InputStream in=Files.newInputStream(archive)){return extract(in,destination,overwrite,limits,progress);}
    }

    /** Fully reads a seekable archive, validating central directory, paths, duplicates and entry CRCs. */
    public static ArchiveResult validate(Path archive,ExtractionLimits limits) throws IOException {
        return validate(archive,limits,null,List.of(),null);
    }

    private static ArchiveResult validate(Path archive,ExtractionLimits limits,Path destination,
            Collection<Path> protectedFiles,Path protectedDirectory) throws IOException {
        Objects.requireNonNull(limits); long entries=0,files=0,dirs=0,total=0,compressed=Files.size(archive);
        Path root=destination==null?null:destination.toAbsolutePath().normalize();
        Path protectedRoot=protectedDirectory==null?null:protectedDirectory.toAbsolutePath().normalize();
        List<Path> protectedPaths=protectedFiles.stream().map(path->path.toAbsolutePath().normalize()).toList();
        Set<String> names=new HashSet<>(); Map<String,ArchiveEntry.Type> types=new HashMap<>(); byte[] buffer=new byte[BUFFER];
        try(ZipFile zip=new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> all=zip.entries();
            while(all.hasMoreElements()) { ZipEntry e=all.nextElement(); if(++entries>limits.maxEntries())throw new IOException("Archive entry limit exceeded");
                String raw=e.getName();String entryName=raw.endsWith("/")?raw.substring(0,raw.length()-1):raw;String key;try{key=String.join("/",ArchivePaths.validate(entryName));}catch(IllegalArgumentException ex){throw new IOException("Unsafe ZIP entry path",ex);}
                if(!names.add(key))throw new IOException("Duplicate ZIP entry: "+key); ArchiveEntry.Type type=e.isDirectory()?ArchiveEntry.Type.DIRECTORY:ArchiveEntry.Type.FILE;checkConflict(types,key,type);types.put(key,type);
                if(root!=null) {
                    Path target=ArchivePaths.resolveContained(root,entryName).toAbsolutePath().normalize();
                    rejectProtectedTarget(target,type,protectedPaths,protectedRoot);
                }
                if(type==ArchiveEntry.Type.DIRECTORY){dirs++;continue;} files++; long size=0;
                try(InputStream in=zip.getInputStream(e)){int n;while((n=in.read(buffer))!=-1){size=Math.addExact(size,n);total=Math.addExact(total,n);if(size>limits.maxEntryBytes()||total>limits.maxTotalBytes())throw new IOException("Archive validation byte limit exceeded");}}
            }
        } catch(ZipException e){throw new IOException("Invalid ZIP archive",e);}
        return new ArchiveResult(files,dirs,total,compressed);
    }

    private static void rejectProtectedTarget(Path target,ArchiveEntry.Type type,Collection<Path> protectedFiles,
            Path protectedDirectory) throws IOException {
        for(Path protectedFile:protectedFiles) {
            if(target.equals(protectedFile) || target.startsWith(protectedFile)
                    || (type==ArchiveEntry.Type.FILE && protectedFile.startsWith(target)))
                throw new IOException("Archive entry conflicts with a protected restoration archive");
            if(Files.exists(target,LinkOption.NOFOLLOW_LINKS) && Files.exists(protectedFile,LinkOption.NOFOLLOW_LINKS)
                    && Files.isSameFile(target,protectedFile))
                throw new IOException("Archive entry aliases a protected restoration archive");
        }
        if(protectedDirectory!=null) {
            if(target.equals(protectedDirectory) || target.startsWith(protectedDirectory)
                    || (type==ArchiveEntry.Type.FILE && protectedDirectory.startsWith(target)))
                throw new IOException("Archive entry conflicts with operation-owned restoration staging");
            for(Path ancestor=target;ancestor!=null;ancestor=ancestor.getParent())
                if(Files.exists(ancestor,LinkOption.NOFOLLOW_LINKS) && Files.exists(protectedDirectory,LinkOption.NOFOLLOW_LINKS)
                        && Files.isSameFile(ancestor,protectedDirectory))
                    throw new IOException("Archive entry aliases operation-owned restoration staging");
        }
    }

    private static void checkConflict(Map<String,ArchiveEntry.Type> types,String name,ArchiveEntry.Type type)throws IOException {
        if(types.containsKey(name))throw new IOException("Duplicate archive entry: "+name);
        int slash=name.indexOf('/');while(slash>=0){String p=name.substring(0,slash);if(types.get(p)==ArchiveEntry.Type.FILE)throw new IOException("File conflicts with child entry: "+p);slash=name.indexOf('/',slash+1);}
        if(type==ArchiveEntry.Type.FILE&&types.keySet().stream().anyMatch(p->p.startsWith(name+"/")))throw new IOException("File conflicts with existing child entry: "+name);
    }
    private static void checkNoLinks(Path root,Path target)throws IOException {
        Path current=root; if(Files.isSymbolicLink(root))throw new IOException("Destination root is a symbolic link");
        for(Path part:root.relativize(target)){current=current.resolve(part);if(Files.isSymbolicLink(current))throw new IOException("Destination path contains a symbolic link");}
    }
    private static void createSafeDirectories(Path dir)throws IOException {
        if(dir==null)return;Path abs=dir.toAbsolutePath().normalize();Path current=abs.getRoot();
        for(Path part:abs){current=current.resolve(part);if(Files.exists(current,LinkOption.NOFOLLOW_LINKS)){if(Files.isSymbolicLink(current)||!Files.isDirectory(current,LinkOption.NOFOLLOW_LINKS))throw new IOException("Unsafe extraction directory: "+current);}else Files.createDirectory(current);}
    }
    private static void notify(Consumer<ArchiveProgress> listener,ArchiveProgress progress){if(listener!=null)listener.accept(progress);}
    private static final class CountingOutputStream extends FilterOutputStream {
        long count;
        CountingOutputStream(OutputStream out){super(out);}
        public void write(int b)throws IOException{long next=Math.addExact(count,1);out.write(b);count=next;}
        public void write(byte[] b,int off,int len)throws IOException{long next=Math.addExact(count,len);out.write(b,off,len);count=next;}
    }
    private static final class NonClosingOutputStream extends FilterOutputStream { NonClosingOutputStream(OutputStream out){super(out);} public void close(){} }
    private static final class NonClosingInputStream extends FilterInputStream { NonClosingInputStream(InputStream in){super(in);} public void close(){} }
}
