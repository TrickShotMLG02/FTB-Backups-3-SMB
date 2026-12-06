package com.trickshotmlg.ftbbackupssmb.archival;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class ZipArchivesTest {
    @TempDir Path temp;
    private ArchiveManifest tree() throws Exception {
        Path a=Files.createDirectories(temp.resolve("source/a")); Path emptyDir=Files.createDirectories(temp.resolve("source/empty"));
        Path text=Files.writeString(a.resolve("text.txt"),"hello 世界"); Path empty=Files.createFile(temp.resolve("source/empty.bin"));
        byte[] binary=new byte[300_000];new Random(27).nextBytes(binary);Path data=Files.write(temp.resolve("source/a/data.bin"),binary);
        return ArchiveManifest.of(List.of(ArchiveEntry.directory(temp.resolve("source"),"root"),ArchiveEntry.directory(a,"root/a"),ArchiveEntry.directory(emptyDir,"root/empty"),ArchiveEntry.file(text,"root/a/text.txt"),ArchiveEntry.file(empty,"root/empty.bin"),ArchiveEntry.file(data,"root/a/data.bin")));
    }
    @Test void roundTripsStreamAndLocalZipWithIndependentZipReader() throws Exception {
        ArchiveManifest manifest=tree(); TrackingOutput output=new TrackingOutput(); List<ArchiveProgress> progress=new ArrayList<>();
        ArchiveResult result=ZipArchives.create(manifest,output,6,progress::add);
        assertFalse(output.closed); assertEquals(output.size(),result.archiveBytes());assertEquals(3,result.files());assertEquals(3,result.directories());assertEquals(300_012,result.uncompressedBytes());assertEquals(manifest.entries().size(),progress.size());
        try(ZipInputStream zip=new ZipInputStream(new ByteArrayInputStream(output.toByteArray()))){int entries=0;while(zip.getNextEntry()!=null){entries++;while(zip.read()!=-1){} }assertEquals(6,entries);}
        Path archive=temp.resolve("tree.zip");Files.write(archive,output.toByteArray());Path dest=temp.resolve("restored");
        ArchiveResult validation=ZipArchives.validate(archive,ExtractionLimits.defaults());assertEquals(result.files(),validation.files());assertEquals(result.uncompressedBytes(),validation.uncompressedBytes());
        TrackingInput input=new TrackingInput(output.toByteArray());ZipArchives.extract(input,dest,false,ExtractionLimits.defaults(),null);assertFalse(input.closed);
        for(String relative:List.of("root/a/text.txt","root/empty.bin","root/a/data.bin")) assertArrayEquals(hash(Files.readAllBytes(temp.resolve("source").resolve(relative.substring(5)))),hash(Files.readAllBytes(dest.resolve(relative))),relative);
        assertTrue(Files.isDirectory(dest.resolve("root/empty")));
    }
    @Test void validatesCompressionAndPreservesCallerOutputOnFailure() throws Exception {
        assertThrows(IllegalArgumentException.class,()->ZipArchives.create(ArchiveManifest.empty(),new ByteArrayOutputStream(),10,null));
        Path missing=temp.resolve("missing"); assertThrows(IOException.class,()->ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(missing,"missing"))),new ByteArrayOutputStream(),-1,null));
        OutputStream failing=new OutputStream(){public void write(int b)throws IOException{throw new IOException("sink");}};
        assertThrows(IOException.class,()->ZipArchives.create(ArchiveManifest.empty(),failing,6,null));
    }
    @Test void localArchiveUsesCreateNewAndReportsExactSize() throws Exception {
        Path file=Files.writeString(temp.resolve("file"),"value"),archive=temp.resolve("created.zip");
        ArchiveResult result=ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(file,"file"))),archive,Deflater.NO_COMPRESSION,null);
        assertEquals(Files.size(archive),result.archiveBytes()); assertThrows(FileAlreadyExistsException.class,()->ZipArchives.create(ArchiveManifest.empty(),archive,6,null));
    }
    @Test void creationAndRecoveryShareEntryAndUncompressedByteBoundaries() throws Exception {
        Path root=Files.createDirectory(temp.resolve("bounded-source"));
        Path directory=Files.createDirectory(root.resolve("empty-directory"));
        Path four=Files.write(root.resolve("four.bin"),new byte[]{1,2,3,4});
        Path two=Files.write(root.resolve("two.bin"),new byte[]{5,6});
        Path empty=Files.createFile(root.resolve("empty.bin"));
        ArchiveManifest manifest=ArchiveManifest.of(List.of(
                ArchiveEntry.directory(directory,"world/empty-directory"),
                ArchiveEntry.file(four,"world/four.bin"),
                ArchiveEntry.file(two,"world/two.bin"),
                ArchiveEntry.file(empty,"world/empty.bin")));
        ExtractionLimits exact=new ExtractionLimits(4,4,6);
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        ArchiveResult created=ZipArchives.create(manifest,bytes,6,exact,null);
        assertEquals(6,created.uncompressedBytes());
        Path archive=Files.write(temp.resolve("bounded.zip"),bytes.toByteArray());
        assertEquals(4,ZipArchives.validate(archive,exact).files()+ZipArchives.validate(archive,exact).directories());
        Path extracted=temp.resolve("bounded-extracted");
        ZipArchives.extract(archive,extracted,false,exact,null);
        assertArrayEquals(Files.readAllBytes(four),Files.readAllBytes(extracted.resolve("world/four.bin")));
        assertArrayEquals(Files.readAllBytes(two),Files.readAllBytes(extracted.resolve("world/two.bin")));
        assertEquals(0,Files.size(extracted.resolve("world/empty.bin")));
        assertTrue(Files.isDirectory(extracted.resolve("world/empty-directory")));

        ArchiveManifest below=ArchiveManifest.of(List.of(ArchiveEntry.file(two,"below.bin"),ArchiveEntry.file(empty,"empty.bin")));
        assertEquals(2,ZipArchives.create(below,new ByteArrayOutputStream(),6,new ExtractionLimits(4,4,6),null).files());
        assertDoesNotThrow(()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(5,5,7),null),
                "the same manifest also sits below the entry, per-file and total byte maxima");

        assertThrows(IOException.class,()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(3,4,6),null));
        assertThrows(IOException.class,()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(4,3,6),null));
        assertThrows(IOException.class,()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(4,4,5),null));
        assertThrows(IOException.class,()->ZipArchives.validate(archive,new ExtractionLimits(3,4,6)));
        assertThrows(IOException.class,()->ZipArchives.validate(archive,new ExtractionLimits(4,3,6)));
        assertThrows(IOException.class,()->ZipArchives.validate(archive,new ExtractionLimits(4,4,5)));
    }

    @Test void actualStreamedBytesAreAuthoritativeWhenSourceGrowsAfterProgress() throws Exception {
        Path first=Files.writeString(temp.resolve("first.bin"),"ok");
        Path second=Files.writeString(temp.resolve("second.bin"),"x");
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(first,"first.bin"),ArchiveEntry.file(second,"second.bin")));
        ByteArrayOutputStream output=new ByteArrayOutputStream();
        IOException failure=assertThrows(IOException.class,()->ZipArchives.create(manifest,output,6,
                new ExtractionLimits(2,4,20),progress->{if(progress.entriesProcessed()==1)try{Files.writeString(second,"oversized");}catch(IOException e){throw new UncheckedIOException(e);}}));
        assertTrue(failure.getMessage().contains("entry uncompressed byte limit"));
        assertTrue(output.size()>0,"failure may leave a partial stream for the caller to discard");
    }

    @Test void totalLimitCountsActualFileBytesAndRejectsOverflowSafely() throws Exception {
        Path first=Files.write(temp.resolve("total-first"),new byte[3]);
        Path second=Files.write(temp.resolve("total-second"),new byte[3]);
        ArchiveManifest manifest=ArchiveManifest.of(List.of(ArchiveEntry.file(first,"a"),ArchiveEntry.file(second,"b")));
        assertDoesNotThrow(()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(2,3,6),null));
        IOException failure=assertThrows(IOException.class,()->ZipArchives.create(manifest,new ByteArrayOutputStream(),6,new ExtractionLimits(2,3,5),null));
        assertTrue(failure.getMessage().contains("total uncompressed byte limit"));
        assertFalse(ZipArchives.exceedsLimit(Long.MAX_VALUE-1,1,Long.MAX_VALUE));
        assertTrue(ZipArchives.exceedsLimit(Long.MAX_VALUE-1,2,Long.MAX_VALUE));
        assertTrue(ZipArchives.exceedsLimit(-1,1,Long.MAX_VALUE));
    }

    @Test void writerNormalizesBackslashPathsToRecoveryCompatibleZipNames() throws Exception {
        Path source=Files.writeString(temp.resolve("path-source"),"compatible");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(source,"nested\\data.bin"))),bytes,6,null);
        Path archive=Files.write(temp.resolve("path-compatible.zip"),bytes.toByteArray());
        assertEquals(1,ZipArchives.validate(archive,ExtractionLimits.defaults()).files());
        Path destination=temp.resolve("path-compatible");ZipArchives.extract(archive,destination,false,ExtractionLimits.defaults(),null);
        assertEquals("compatible",Files.readString(destination.resolve("nested/data.bin")));
    }
    @Test void extractionHonorsOverwriteAndPreservesDestinationOnBadArchive() throws Exception {
        Path file=Files.writeString(temp.resolve("input"),"new");ByteArrayOutputStream bytes=new ByteArrayOutputStream();ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(file,"value"))),bytes,6,null);
        Path dest=Files.createDirectory(temp.resolve("dest")), existing=Files.writeString(dest.resolve("value"),"old");
        assertThrows(FileAlreadyExistsException.class,()->ZipArchives.extract(new ByteArrayInputStream(bytes.toByteArray()),dest,false,ExtractionLimits.defaults(),null));assertEquals("old",Files.readString(existing));
        ZipArchives.extract(new ByteArrayInputStream(bytes.toByteArray()),dest,true,ExtractionLimits.defaults(),null);assertEquals("new",Files.readString(existing));
    }
    @Test void restorationExtractionRejectsSourceAndStagingResourceConflictsBeforeWrites() throws Exception {
        Path destination=Files.createDirectory(temp.resolve("restore-source-destination"));
        Path archive=destination.resolve("source.zip");Files.write(archive,zip("new.txt","must not be written","source.zip","replacement"));byte[] original=Files.readAllBytes(archive);
        assertThrows(IOException.class,()->ZipArchives.extractRestorationArchive(archive,destination,true,ExtractionLimits.defaults(),null,List.of(archive),null));
        assertArrayEquals(original,Files.readAllBytes(archive));
        assertFalse(Files.exists(destination.resolve("new.txt")),"preflight rejects a later conflict before writing earlier entries");
        try(var entries=Files.list(destination)){assertEquals(List.of(archive),entries.toList());}

        Path externalArchive=Files.write(temp.resolve("external-source.zip"),zip("alias.zip","replacement"));
        Path aliasDestination=Files.createDirectory(temp.resolve("restore-hard-link-destination"));
        Path alias=aliasDestination.resolve("alias.zip");
        boolean hardLinkCreated=true;
        try{Files.createLink(alias,externalArchive);}catch(UnsupportedOperationException|IOException|SecurityException unavailable){hardLinkCreated=false;}
        if(hardLinkCreated){
            byte[] externalOriginal=Files.readAllBytes(externalArchive);
            assertThrows(IOException.class,()->ZipArchives.extractRestorationArchive(externalArchive,aliasDestination,true,ExtractionLimits.defaults(),null,List.of(externalArchive),null));
            assertArrayEquals(externalOriginal,Files.readAllBytes(externalArchive));
            assertTrue(Files.isSameFile(alias,externalArchive));
        }

        Path stageArchive=Files.write(temp.resolve("stage-entry.zip"),zip("private-stage/partial.zip","conflict"));
        Path stageDestination=temp.resolve("stage-conflict-destination");
        assertThrows(IOException.class,()->ZipArchives.extractRestorationArchive(stageArchive,stageDestination,true,ExtractionLimits.defaults(),null,List.of(stageArchive),stageDestination.resolve("private-stage")));
        assertFalse(Files.exists(stageDestination),"protected-entry validation happens before destination creation");

        Path symlinkDestination=Files.createDirectory(temp.resolve("stage-alias-destination"));
        Path operationStage=Files.createDirectory(temp.resolve("operation-stage"));
        try{Files.createSymbolicLink(symlinkDestination.resolve("alias"),operationStage);}catch(UnsupportedOperationException|IOException|SecurityException unavailable){return;}
        Path symlinkArchive=Files.write(temp.resolve("stage-alias.zip"),zip("safe.txt","not written","alias/payload.zip","conflict"));
        assertThrows(IOException.class,()->ZipArchives.extractRestorationArchive(symlinkArchive,symlinkDestination,true,ExtractionLimits.defaults(),null,List.of(symlinkArchive),operationStage));
        assertFalse(Files.exists(symlinkDestination.resolve("safe.txt")),"symlink aliases are rejected during preflight before earlier entries are written");
    }
    @Test void rejectsTraversalDuplicatesCorruptionAndExtractionLimits() throws Exception {
        Path dest=Files.createDirectory(temp.resolve("safe"));
        byte[] traversal=zip("../escape","bad");assertThrows(IOException.class,()->ZipArchives.extract(new ByteArrayInputStream(traversal),dest,false,ExtractionLimits.defaults(),null));assertFalse(Files.exists(temp.resolve("escape")));
        byte[] duplicate=duplicateZip();assertThrows(IOException.class,()->ZipArchives.extract(new ByteArrayInputStream(duplicate),dest,false,ExtractionLimits.defaults(),null));
        assertThrows(IOException.class,()->ZipArchives.extract(new ByteArrayInputStream(zip("large","0123456789")),dest,false,new ExtractionLimits(3,5,20),null));
        Path invalid=Files.write(temp.resolve("invalid.zip"),new byte[]{1,2,3});assertThrows(IOException.class,()->ZipArchives.validate(invalid,ExtractionLimits.defaults()));
        byte[] valid=zip("crc","payload");valid[33]^=1;Path corrupt=Files.write(temp.resolve("corrupt.zip"),valid);
        assertThrows(IOException.class,()->ZipArchives.validate(corrupt,ExtractionLimits.defaults()));
        byte[] truncated=Arrays.copyOf(zip("truncated","data"),24);Path partial=Files.write(temp.resolve("partial.zip"),truncated);
        assertThrows(IOException.class,()->ZipArchives.validate(partial,ExtractionLimits.defaults()));
    }
    @Test void rejectsSymbolicLinkDestinationParents() throws Exception {
        Path outside=Files.createDirectory(temp.resolve("outside")), dest=Files.createDirectory(temp.resolve("dest"));
        try { Files.createSymbolicLink(dest.resolve("link"),outside); } catch(UnsupportedOperationException|SecurityException e){return;}
        byte[] archive=zip("link/payload","bad");assertThrows(IOException.class,()->ZipArchives.extract(new ByteArrayInputStream(archive),dest,false,ExtractionLimits.defaults(),null));assertFalse(Files.exists(outside.resolve("payload")));
    }
    private static byte[] zip(String... pairs)throws IOException{ByteArrayOutputStream out=new ByteArrayOutputStream();try(ZipOutputStream zip=new ZipOutputStream(out)){for(int i=0;i<pairs.length;i+=2){zip.putNextEntry(new ZipEntry(pairs[i]));zip.write(pairs[i+1].getBytes(java.nio.charset.StandardCharsets.UTF_8));zip.closeEntry();}}return out.toByteArray();}
    private static byte[] duplicateZip()throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes);byte[] name="dup".getBytes(java.nio.charset.StandardCharsets.UTF_8);int centralOffset=0;
        for(int i=0;i<2;i++){int crc=(int)crc(new byte[]{(byte)('a'+i)});out.writeInt(Integer.reverseBytes(0x04034b50));out.writeShort(Short.reverseBytes((short)20));out.writeShort(0);out.writeShort(Short.reverseBytes((short)0));out.writeInt(0);out.writeInt(Integer.reverseBytes(crc));out.writeInt(Integer.reverseBytes(1));out.writeInt(Integer.reverseBytes(1));out.writeShort(Short.reverseBytes((short)name.length));out.writeShort(0);out.write(name);out.writeByte('a'+i);}
        int centralStart=bytes.size();for(int i=0;i<2;i++){int crc=(int)crc(new byte[]{(byte)('a'+i)});out.writeInt(Integer.reverseBytes(0x02014b50));out.writeShort(Short.reverseBytes((short)20));out.writeShort(Short.reverseBytes((short)20));out.writeShort(0);out.writeShort(Short.reverseBytes((short)0));out.writeInt(0);out.writeInt(Integer.reverseBytes(crc));out.writeInt(Integer.reverseBytes(1));out.writeInt(Integer.reverseBytes(1));out.writeShort(Short.reverseBytes((short)name.length));out.writeShort(0);out.writeShort(0);out.writeShort(0);out.writeShort(0);out.writeInt(0);out.writeInt(Integer.reverseBytes(centralOffset));out.write(name);centralOffset+=30+name.length+1;}
        int centralSize=bytes.size()-centralStart;out.writeInt(Integer.reverseBytes(0x06054b50));out.writeShort(0);out.writeShort(0);out.writeShort(Short.reverseBytes((short)2));out.writeShort(Short.reverseBytes((short)2));out.writeInt(Integer.reverseBytes(centralSize));out.writeInt(Integer.reverseBytes(centralStart));out.writeShort(0);return bytes.toByteArray();
    }
    private static long crc(byte[] data){java.util.zip.CRC32 crc=new java.util.zip.CRC32();crc.update(data);return crc.getValue();}
    private static byte[] hash(byte[] bytes)throws Exception{return MessageDigest.getInstance("SHA-256").digest(bytes);}
    private static final class TrackingOutput extends ByteArrayOutputStream{boolean closed;@Override public void close()throws IOException{closed=true;super.close();}}
    private static final class TrackingInput extends ByteArrayInputStream{boolean closed;TrackingInput(byte[] b){super(b);}@Override public void close()throws IOException{closed=true;super.close();}}
}
