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

    @Test void configuredVerificationIsPreservedWhenLocalDeletionCannotBeManaged() {
        assertEquals(VerificationPolicy.SIZE,
                settings(445, 1, "pass", VerificationPolicy.SIZE, true).backupOptions().verification());
        assertEquals(VerificationPolicy.SHA256,
                settings(445, 1, "pass", VerificationPolicy.SHA256, true).backupOptions().verification());
    }

    @Test void legacyRetentionConfigurationContinuesToEnableOwnership() {
        SmbAddonSettings legacy = new SmbAddonSettings("host", 445, "share", "", "", "user", "", "pass",
                10, 60, true, false, VerificationPolicy.SHA256, false, true, "Survival-1", 20, 0, 0);

        assertTrue(legacy.effectiveOwnershipEnabled());
        assertEquals("survival-1", legacy.validatedEffectiveOwnerId());
        assertEquals("survival-1", legacy.retentionPolicy().ownerId());
    }

    @Test void independentOwnershipDoesNotRequireRetentionLimits() {
        SmbAddonSettings independent = ownershipSettings(true, "Survival", false, "", 0, 0, 0,
                VerificationPolicy.SHA256);

        assertTrue(independent.effectiveOwnershipEnabled());
        assertEquals("survival", independent.validatedEffectiveOwnerId());
        assertNull(independent.retentionPolicy());
    }

    @Test void legacyRetentionOwnerIsFallbackForIndependentOwnership() {
        SmbAddonSettings independent = ownershipSettings(true, "", false, "Legacy-Survival", 0, 0, 0,
                VerificationPolicy.SHA256);
        assertEquals("legacy-survival", independent.validatedEffectiveOwnerId());
        assertNull(independent.retentionPolicy());
    }

    @Test void preferredAndLegacyOwnerIdsMustHaveMatchingCanonicalIdentity() {
        SmbAddonSettings matching = ownershipSettings(true, "Survival", true, "survival", 10, 0, 0,
                VerificationPolicy.SHA256);
        assertEquals("survival", matching.validatedEffectiveOwnerId());
        assertEquals("survival", matching.retentionPolicy().ownerId());

        SmbAddonSettings conflicting = ownershipSettings(true, "survival-a", true, "survival-b", 10, 0, 0,
                VerificationPolicy.SHA256);
        assertTrue(assertThrows(IllegalStateException.class, conflicting::validatedEffectiveOwnerId)
                .getMessage().contains("different owners"));
        assertThrows(IllegalStateException.class, conflicting::retentionPolicy);
    }

    @Test void activeOwnershipRequiresValidEffectiveOwnerAndSha256() {
        SmbAddonSettings missing = ownershipSettings(true, "", false, "", 0, 0, 0, VerificationPolicy.SHA256);
        assertThrows(IllegalStateException.class, missing::validatedEffectiveOwnerId);
        SmbAddonSettings invalid = ownershipSettings(true, "CON", false, "", 0, 0, 0, VerificationPolicy.SHA256);
        assertThrows(IllegalStateException.class, invalid::validatedEffectiveOwnerId);
        SmbAddonSettings wrongVerification = ownershipSettings(true, "survival", false, "", 0, 0, 0,
                VerificationPolicy.SIZE);
        assertTrue(assertThrows(IllegalStateException.class, wrongVerification::validatedEffectiveOwnerId)
                .getMessage().contains("SHA256"));
    }

    @Test void invalidEnabledRetentionLimitDoesNotInvalidateIndependentOwnerIdentity() {
        SmbAddonSettings settings = ownershipSettings(true, "survival", true, "", 0, 0, Long.MAX_VALUE,
                VerificationPolicy.SHA256);
        assertEquals("survival", settings.validatedEffectiveOwnerId());
        assertThrows(IllegalArgumentException.class, settings::retentionPolicy,
                "the retention byte conversion must be validated before the workflow attempts cleanup");
    }

    @Test void disabledOwnershipIgnoresOwnerIdsAndRetentionLimits() {
        SmbAddonSettings defaults = ownershipSettings(false, "", false, "", 0, 0, 0, VerificationPolicy.SIZE);
        assertFalse(defaults.effectiveOwnershipEnabled());
        assertNull(defaults.effectiveOwnerId());
        assertNull(defaults.retentionPolicy());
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
        assertEquals(BackupCreationMode.LOCAL_FIRST, settings.creationMode());
    }

    @Test void remoteOnlyValidationRequiresSha256ManagedOwnershipButNotRetention() {
        SmbAddonSettings noRetention = remoteOnly(true, "Survival", false, "", VerificationPolicy.SHA256, true, 0);
        assertEquals("survival", noRetention.validateRemoteOnlyConfiguration());
        assertNull(noRetention.retentionPolicy());
        assertEquals(7, noRetention.backupOptions(7).compressionLevel());

        SmbAddonSettings withRetention = remoteOnly(false, "survival", true, "", VerificationPolicy.SHA256, false, 2);
        assertEquals("survival", withRetention.validateRemoteOnlyConfiguration());
        assertEquals(2, withRetention.retentionPolicy().maxBackups());
        assertEquals("legacy-survival", remoteOnly(false, "", true, "legacy-survival", VerificationPolicy.SHA256, false, 2)
                .validateRemoteOnlyConfiguration(), "retention.owner_id remains the compatibility fallback");

        assertThrows(IllegalStateException.class, () -> remoteOnly(false, "", false, "", VerificationPolicy.SHA256, false, 0)
                .validateRemoteOnlyConfiguration());
        assertThrows(IllegalStateException.class, () -> remoteOnly(false, "survival", false, "", VerificationPolicy.SIZE, true, 0)
                .validateRemoteOnlyConfiguration());
        assertThrows(IllegalStateException.class, () -> remoteOnly(false, "survival", false, "", VerificationPolicy.NONE, true, 0)
                .validateRemoteOnlyConfiguration());
        assertThrows(IllegalStateException.class, () -> remoteOnly(false, "owner-a", false, "owner-b", VerificationPolicy.SHA256, true, 0)
                .validateRemoteOnlyConfiguration());
        assertThrows(IllegalArgumentException.class, () -> remoteOnly(false, "survival", true, "", VerificationPolicy.SHA256, false, 0)
                .validateRemoteOnlyConfiguration());
    }

    private static SmbAddonSettings remoteOnly(boolean deleteLocal, String owner, boolean retention, String legacyOwner,
            VerificationPolicy verification, boolean ownershipEnabled, int maxBackups) {
        return new SmbAddonSettings("host", 445, "share", "", "", "user", "", "pass", 10, 60,
                true, false, verification, deleteLocal, ownershipEnabled, owner, retention, legacyOwner,
                maxBackups, 0, 0, BackupCreationMode.REMOTE_ONLY);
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

    private static SmbAddonSettings ownershipSettings(boolean ownershipEnabled, String ownershipOwner,
            boolean retentionEnabled, String retentionOwner, int maxBackups, int maxAgeDays,
            long maxTotalSize, VerificationPolicy verification) {
        return new SmbAddonSettings("host", 445, "share", "", "", "user", "", "pass", 10, 60,
                true, false, verification, false, ownershipEnabled, ownershipOwner,
                retentionEnabled, retentionOwner, maxBackups, maxAgeDays, maxTotalSize);
    }
}
