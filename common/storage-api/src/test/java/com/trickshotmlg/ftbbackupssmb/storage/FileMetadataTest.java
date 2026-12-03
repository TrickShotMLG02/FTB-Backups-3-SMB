package com.trickshotmlg.ftbbackupssmb.storage;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class FileMetadataTest {
    @Test void acceptsLargeFileSizesAndUnknownDirectorySize() {
        assertEquals((long)Integer.MAX_VALUE+10,new FileMetadata(RemotePath.of("large"),false,(long)Integer.MAX_VALUE+10,null).size());
        assertEquals(-1,new FileMetadata(RemotePath.of("folder"),true,-1,Instant.EPOCH).size());
    }
    @Test void rejectsNegativeSizesBelowUnknownSentinel() {
        assertThrows(IllegalArgumentException.class,()->new FileMetadata(RemotePath.of("bad"),false,-2,null));
        assertThrows(NullPointerException.class,()->new FileMetadata(null,false,0,null));
    }
}
