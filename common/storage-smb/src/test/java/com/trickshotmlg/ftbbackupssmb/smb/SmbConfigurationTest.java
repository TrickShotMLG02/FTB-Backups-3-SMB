package com.trickshotmlg.ftbbackupssmb.smb;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

class SmbConfigurationTest {
    private SmbConfiguration config(int port, Duration timeout) {
        return new SmbConfiguration("server", port, "backups", RemotePath.of("root"), "user", "secret",
                "DOMAIN", timeout, Duration.ofSeconds(30), true, false);
    }
    @Test void redactsPasswordFromText() {
        assertFalse(config(445, Duration.ofSeconds(5)).toString().contains("secret"));
    }
    @Test void validatesPortAndTimeout() {
        assertThrows(IllegalArgumentException.class, () -> config(0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> config(445, Duration.ZERO));
    }
    @ParameterizedTest @ValueSource(strings={"", " ", "share/name", "share\\name"})
    void rejectsInvalidHostOrShare(String value) {
        assertThrows(IllegalArgumentException.class,()->new SmbConfiguration(value,445,"share",RemotePath.of(""),"user","pw","",Duration.ofSeconds(1),Duration.ofSeconds(2),false,false));
        assertThrows(IllegalArgumentException.class,()->new SmbConfiguration("host",445,value,RemotePath.of(""),"user","pw","",Duration.ofSeconds(1),Duration.ofSeconds(2),false,false));
    }
    @ParameterizedTest @ValueSource(longs={0,-1,2147483648L})
    void rejectsInvalidTimeouts(long millis) {
        assertThrows(IllegalArgumentException.class,()->config(445,Duration.ofMillis(millis)));
    }
    @Test void retainsOptionalDomainAndEnforcementFlags() {
        SmbConfiguration c=config(1445,Duration.ofSeconds(8));
        assertEquals("DOMAIN",c.domain()); assertEquals(1445,c.port());
        assertTrue(c.signingRequired()); assertFalse(c.encryptionRequired());
        assertEquals("root",c.directory().toString());
    }
}
