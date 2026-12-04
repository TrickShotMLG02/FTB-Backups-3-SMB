package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SmbAddonSettingsTest {
    private SmbAddonSettings valid() {
        return new SmbAddonSettings("server.example", 1445, "backups", "worlds\\prod", "DOMAIN", "backup_user",
                "GAME_SMB_SECRET", "", 10, 60, true, true, VerificationPolicy.SHA256, false);
    }

    @Test void environmentPasswordIsUsedWhenAvailable() {
        var configuration = valid().toSmbConfiguration(key -> "GAME_SMB_SECRET".equals(key) ? "private-value" : null);
        assertEquals("private-value", configuration.password());
        assertEquals(RemotePath.of("worlds/prod"), configuration.directory());
    }

    @Test void directPasswordIsFallbackWhenEnvironmentValueIsMissingOrEmpty() {
        for (String environmentValue : new String[]{null, ""}) {
            var settings = withCredentials("GAME_SMB_SECRET", "config-secret");
            assertEquals("config-secret", settings.toSmbConfiguration(key -> environmentValue).password());
        }
    }

    @Test void environmentPasswordTakesPrecedenceWithoutTrimmingEitherValue() {
        var settings = withCredentials("GAME_SMB_SECRET", "  config secret  ");
        assertEquals("  env secret  ", settings.toSmbConfiguration(key -> "  env secret  ").password());
        assertEquals("  config secret  ", withCredentials("", "  config secret  ").toSmbConfiguration(key -> {
            fail("empty environment name must disable lookup");
            return null;
        }).password());
    }

    @Test void missingCredentialsAndInvalidEnvironmentNamesHaveActionableRedactedErrors() {
        var missing = withCredentials("GAME_SMB_SECRET", "");
        assertTrue(assertThrows(IllegalStateException.class, () -> missing.toSmbConfiguration(key -> null))
                .getMessage().contains("configure smb.password"));
        assertTrue(assertThrows(IllegalStateException.class, () -> withCredentials("BAD-NAME", "pass")
                .toSmbConfiguration(key -> null)).getMessage().contains("valid environment variable"));
        assertThrows(IllegalStateException.class, () -> withCredentials("", "").toSmbConfiguration(key -> null));
    }

    @Test void credentialsAreNotExposedBySettingsOrStorageRepresentations() {
        var settings = withCredentials("GAME_SMB_SECRET", "config-secret");
        var smb = settings.toSmbConfiguration(key -> "environment-secret");
        for (String text : new String[]{settings.toString(), smb.toString()}) {
            assertFalse(text.contains("config-secret"));
            assertFalse(text.contains("environment-secret"));
        }
    }

    @Test void validatesPortTimeoutEnvironmentNameAndRemoteDirectory() {
        assertThrows(IllegalArgumentException.class, () -> settings(0, 1, "PASS", VerificationPolicy.SHA256, false));
        assertThrows(IllegalArgumentException.class, () -> settings(445, 0, "PASS", VerificationPolicy.SHA256, false));
        assertThrows(IllegalStateException.class, () -> withCredentials("BAD-NAME", "PASS").toSmbConfiguration(key -> null));
        assertThrows(IllegalStateException.class, () -> new SmbAddonSettings("host", 445, "share", "../escape", "", "user",
                "", "PASS", 1, 1, true, false, VerificationPolicy.SHA256, false).toSmbConfiguration(key -> null));
    }

    @Test void localDeletionRequiresSha256Verification() {
        assertThrows(IllegalStateException.class, () -> settings(445, 1, "pass", VerificationPolicy.SIZE, true).backupOptions());
        assertEquals(VerificationPolicy.SHA256,
                settings(445, 1, "pass", VerificationPolicy.SHA256, true).backupOptions().verification());
    }

    @Test void remoteFilenameIsResolvedUnderConfiguredDirectoryAndRejectsTraversal() {
        assertEquals(RemotePath.of("daily.zip"), valid().remotePath("daily.zip"));
        assertThrows(IllegalStateException.class, () -> valid().remotePath("../other.zip"));
        assertThrows(IllegalStateException.class, () -> valid().remotePath("nested/backup.zip"));
    }

    @Test void settingsAreImmutableAndDirectPasswordIsRedacted() {
        var settings = valid();
        assertEquals(VerificationPolicy.SHA256, settings.verification());
        assertFalse(withCredentials("", "config-secret").toString().contains("config-secret"));
    }

    private static SmbAddonSettings withCredentials(String environmentName, String directPassword) {
        return new SmbAddonSettings("host", 445, "share", "", "", "user", environmentName, directPassword,
                10, 60, true, false, VerificationPolicy.SHA256, false);
    }

    private static SmbAddonSettings settings(int port, int timeout, String password, VerificationPolicy verification,
                                             boolean deleteLocal) {
        return new SmbAddonSettings("host", port, "share", "", "", "user", "", password, timeout, 60,
                true, false, verification, deleteLocal);
    }
}
