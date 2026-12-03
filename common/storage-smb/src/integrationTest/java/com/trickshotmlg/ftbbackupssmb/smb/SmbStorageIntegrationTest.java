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
            RemotePath target=RemotePath.of("nested/世界.bin"); storage.createDirectories(RemotePath.of("nested"));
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

    @Test void rejectsBadCredentials() {
        assertThrows(Exception.class,()->new SmbStorage(new SmbConfiguration(SAMBA.getHost(),SAMBA.getMappedPort(445),"backups",RemotePath.of(""),USER,"wrong","",Duration.ofSeconds(3),Duration.ofSeconds(5),false,false)));
    }
}
