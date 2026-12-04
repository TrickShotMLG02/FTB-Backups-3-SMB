package com.trickshotmlg.ftbbackupssmb.smb;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import java.time.Duration;
import java.security.MessageDigest;
import static org.junit.jupiter.api.Assertions.*;

/** End-to-end tests against an isolated Samba server. */
class SmbStorageIntegrationTest {
    static final String USER="backup_test", PASSWORD="test-only-password", SHARE="backups";
    @SuppressWarnings("resource")
    static final GenericContainer<?> SAMBA = new GenericContainer<>(DockerImageName.parse("ghcr.io/dockur/samba:4.23.10@sha256:d8d025664cf6c39bc727309830b71475fdff83499e1eb75f16849cf2c5526cb3"))
            .withExposedPorts(445)
            .withEnv("NAME", SHARE).withEnv("USER",USER).withEnv("PASS",PASSWORD);

    @BeforeAll static void start() { SAMBA.start(); }
    @AfterAll static void stop() { SAMBA.stop(); }
    SmbStorage open() throws Exception {
        return new SmbStorage(new SmbConfiguration(SAMBA.getHost(), SAMBA.getMappedPort(445), "backups", RemotePath.of("tests"), USER, PASSWORD, "", Duration.ofSeconds(5), Duration.ofSeconds(15), false, false));
    }

    @Test void streamsPreserveBinaryContentAndMetadata() throws Exception {
        byte[] expected=new byte[3*1024*1024+17]; new java.util.Random(943).nextBytes(expected);
        try(SmbStorage storage=open()) {
            RemotePath target=RemotePath.of("nested/\u4e16\u754c.bin"); storage.createDirectories(RemotePath.of("nested"));
            try(var out=storage.openOutput(target)) { for(int i=0;i<expected.length;i+=4093) out.write(expected,i,Math.min(4093,expected.length-i)); }
            assertTrue(storage.exists(target)); assertEquals(expected.length,storage.metadata(target).orElseThrow().size());
            byte[] actual; try(var in=storage.openInput(target)) { actual=in.readAllBytes(); }
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(expected),MessageDigest.getInstance("SHA-256").digest(actual));
            assertTrue(storage.list(RemotePath.of("nested")).stream().anyMatch(m->m.path().equals(target)));
        }
    }

    @Test void missingPathIsAbsentAndClosedStorageRejectsOperations() throws Exception {
        SmbStorage storage=open();
        assertTrue(storage.metadata(RemotePath.of("missing")).isEmpty());
        storage.close(); storage.close();
        assertThrows(Exception.class,()->storage.exists(RemotePath.of("missing")));
    }

    @Test void overwriteMoveDeleteAndEmptyFiles() throws Exception {
        try(SmbStorage storage=open()) {
            String id=java.util.UUID.randomUUID().toString();
            RemotePath dir=RemotePath.of(id+"/nested"), source=RemotePath.of(id+"/empty"), target=RemotePath.of(id+"/nested/final");
            storage.createDirectories(dir);
            assertTrue(storage.list(RemotePath.of(id)).stream().anyMatch(item -> item.directory()));
            try(var out=storage.openOutput(source)){ }
            assertEquals(0,storage.metadata(source).orElseThrow().size());
            assertThrows(Exception.class,()->storage.openOutput(source));
            try(var out=storage.openOutput(source,true)){out.write(new byte[]{1,2,3});}
            storage.move(source,target);
            assertTrue(storage.exists(target)); assertFalse(storage.exists(source));
            try(var out=storage.openOutput(source)){out.write(7);}
            assertThrows(Exception.class,()->storage.move(target,source));
            storage.move(target,source,true);
            assertEquals(3,storage.metadata(source).orElseThrow().size());
            storage.delete(source); assertFalse(storage.exists(source));
        }
    }

    @Test void wrongUsernameAndMissingShareAreRejected() {
        assertThrows(Exception.class,()->new SmbStorage(new SmbConfiguration(SAMBA.getHost(),SAMBA.getMappedPort(445),SHARE,RemotePath.of(""),"no_such_user",PASSWORD,"",Duration.ofSeconds(3),Duration.ofSeconds(5),false,false)));
        assertThrows(Exception.class,()->new SmbStorage(new SmbConfiguration(SAMBA.getHost(),SAMBA.getMappedPort(445),"missing",RemotePath.of(""),USER,PASSWORD,"",Duration.ofSeconds(3),Duration.ofSeconds(5),false,false)));
    }

    @Test void repeatedDirectoryEnumerationAcrossShortLivedConnections() throws Exception {
        RemotePath directory=RemotePath.of("retention-enumeration");
        try(SmbStorage storage=open()) {
            storage.createDirectories(directory);
            try(var out=storage.openOutput(directory.resolve("record"))) { out.write(1); }
        }

        for(int i=0;i<5;i++) {
            try(SmbStorage storage=open()) {
                assertTrue(storage.list(directory).stream().anyMatch(item -> item.path().equals(directory.resolve("record"))));
            }
        }
    }

    @Test void rejectsBadCredentials() {
        assertThrows(Exception.class,()->new SmbStorage(new SmbConfiguration(SAMBA.getHost(),SAMBA.getMappedPort(445),"backups",RemotePath.of(""),USER,"wrong","",Duration.ofSeconds(3),Duration.ofSeconds(5),false,false)));
    }
}
