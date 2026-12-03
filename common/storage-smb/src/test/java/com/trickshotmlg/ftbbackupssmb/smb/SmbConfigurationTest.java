package com.trickshotmlg.ftbbackupssmb.smb;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;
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
}
