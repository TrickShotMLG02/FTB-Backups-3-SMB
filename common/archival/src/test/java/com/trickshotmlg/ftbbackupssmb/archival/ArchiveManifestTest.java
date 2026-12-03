package com.trickshotmlg.ftbbackupssmb.archival;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ArchiveManifestTest {
    @TempDir Path temp;
    @Test void keepsExplicitSelectionImmutableAndSupportsMultipleSources() {
        var mutable=new ArrayList<>(List.of(ArchiveEntry.file(temp.resolve("one"),"世界/a.txt"),ArchiveEntry.directory(temp.resolve("two"),"empty")));
        var manifest=ArchiveManifest.of(mutable); mutable.clear();
        assertEquals(2,manifest.entries().size()); assertEquals(1,manifest.fileCount());
        assertThrows(UnsupportedOperationException.class,()->manifest.entries().clear());
    }
    @Test void rejectsDuplicateAndFileDirectoryConflicts() {
        assertThrows(IllegalArgumentException.class,()->ArchiveManifest.of(List.of(ArchiveEntry.file(temp,"same"),ArchiveEntry.file(temp,"same"))));
        assertThrows(IllegalArgumentException.class,()->ArchiveManifest.of(List.of(ArchiveEntry.file(temp,"a"),ArchiveEntry.file(temp,"a/b"))));
        assertThrows(IllegalArgumentException.class,()->ArchiveManifest.of(List.of(ArchiveEntry.file(temp,"a/b"),ArchiveEntry.file(temp,"a"))));
        assertTrue(ArchiveManifest.empty().entries().isEmpty());
    }
    @Test void rejectsUnsafeNames() {
        for(String name:List.of("../x","a/../../x","/root","C:/drive","\\\\server\\share","a//b","a/./b","a/"))
            assertThrows(IllegalArgumentException.class,()->ArchiveEntry.file(temp,name),name);
    }
    @Test void sourceSymlinksAreNotFollowed() throws Exception {
        Path target=Files.writeString(temp.resolve("target"),"secret"), link=temp.resolve("link");
        try { Files.createSymbolicLink(link,target.getFileName()); } catch(UnsupportedOperationException|SecurityException e){return;}
        assertThrows(java.io.IOException.class,()->ZipArchives.create(ArchiveManifest.of(List.of(ArchiveEntry.file(link,"link"))),new java.io.ByteArrayOutputStream(),6,null));
    }
}
