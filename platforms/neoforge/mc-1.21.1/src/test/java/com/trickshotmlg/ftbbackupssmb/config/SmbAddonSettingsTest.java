package com.trickshotmlg.ftbbackupssmb.config;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SmbAddonSettingsTest {
    private SmbAddonSettings valid() {
        return new SmbAddonSettings("server.example", 1445, "backups", "worlds\\prod", "DOMAIN", "backup_user",
                "GAME_SMB_SECRET", 10, 60, true, true, VerificationPolicy.SHA256);
    }

    @Test void resolvesOnlyEnvironmentSuppliedPasswordAndMapsSettings() {
        var config = valid().toSmbConfiguration(key -> "GAME_SMB_SECRET".equals(key) ? "private-value" : null);
        assertEquals("server.example", config.host());
        assertEquals(1445, config.port());
        assertEquals("backups", config.share());
        assertEquals(RemotePath.of("worlds/prod"), config.directory());
        assertEquals("DOMAIN", config.domain());
        assertEquals("private-value", config.password());
        assertTrue(config.signingRequired());
        assertTrue(config.encryptionRequired());
        assertFalse(config.toString().contains("private-value"));
    }

    @Test void missingValuesAndEnvironmentVariablesHaveActionableRedactedErrors() {
        var settings = valid();
        var missing = assertThrows(IllegalStateException.class, () -> settings.toSmbConfiguration(key -> null));
        assertTrue(missing.getMessage().contains("GAME_SMB_SECRET"));
        assertFalse(missing.getMessage().contains("private-value"));
        var missingHost = new SmbAddonSettings("", 445, "share", "", "", "user", "PASSWORD", 10, 60,
                true, false, VerificationPolicy.SIZE);
        assertTrue(assertThrows(IllegalStateException.class, () -> missingHost.toSmbConfiguration(key -> "x"))
                .getMessage().contains("smb.host"));
    }

    @Test void validatesPortTimeoutEnvironmentNameAndRemoteDirectory() {
        assertThrows(IllegalArgumentException.class, () -> new SmbAddonSettings("host", 0, "share", "", "", "user", "PASS", 1, 1, true, false, VerificationPolicy.NONE));
        assertThrows(IllegalArgumentException.class, () -> new SmbAddonSettings("host", 445, "share", "", "", "user", "PASS", 0, 1, true, false, VerificationPolicy.NONE));
        var badEnvironment = new SmbAddonSettings("host", 445, "share", "", "", "user", "BAD-NAME", 1, 1, true, false, VerificationPolicy.NONE);
        assertThrows(IllegalStateException.class, () -> badEnvironment.toSmbConfiguration(key -> "secret"));
        var badDirectory = new SmbAddonSettings("host", 445, "share", "../escape", "", "user", "PASS", 1, 1, true, false, VerificationPolicy.NONE);
        assertThrows(IllegalStateException.class, () -> badDirectory.toSmbConfiguration(key -> "secret"));
    }

    @Test void remoteFilenameIsResolvedUnderConfiguredDirectoryAndRejectsTraversal() {
        assertEquals(RemotePath.of("daily.zip"), valid().remotePath("daily.zip"));
        assertThrows(IllegalStateException.class, () -> valid().remotePath("../other.zip"));
        assertThrows(IllegalStateException.class, () -> valid().remotePath("nested/backup.zip"));
    }

    @Test void snapshotsAreImmutableAndNeverContainResolvedSecret() {
        var settings = valid();
        assertEquals(VerificationPolicy.SHA256, settings.verification());
        assertEquals(60, settings.socketTimeoutSeconds());
        assertFalse(settings.toString().contains("private-value"));
    }
}
