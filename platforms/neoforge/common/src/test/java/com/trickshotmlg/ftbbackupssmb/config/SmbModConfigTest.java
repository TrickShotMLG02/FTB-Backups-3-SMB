package com.trickshotmlg.ftbbackupssmb.config;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import net.neoforged.neoforge.common.ModConfigSpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SmbModConfigTest {
    @Test void buildsWithoutCredentialsAndDefaultsToRemoteSha256Verification() {
        assertNotNull(SmbModConfig.SPEC);
        assertEquals("", defaultValue("smb.host"));
        assertEquals(445, defaultValue("smb.port"));
        assertEquals("", defaultValue("smb.share"));
        assertEquals("FTB_SMB_PASSWORD", defaultValue("smb.password_env"));
        assertEquals("", defaultValue("smb.password"));
        assertEquals(10, defaultValue("connection.connect_timeout_seconds"));
        assertEquals(60, defaultValue("connection.socket_timeout_seconds"));
        assertEquals(true, defaultValue("connection.require_signing"));
        assertEquals(false, defaultValue("connection.require_encryption"));
        assertEquals("LOCAL_FIRST", defaultValue("backup.creation_mode"));
        assertEquals(VerificationPolicy.SHA256.name(), defaultValue("backup.verification"));
        assertEquals(false, defaultValue("backup.delete_local_after_upload"));
        assertEquals(false, defaultValue("ownership.enabled"));
        assertEquals("", defaultValue("ownership.owner_id"));
        assertEquals(false, defaultValue("retention.enabled"));
        assertEquals("", defaultValue("retention.owner_id"));
        assertEquals(20, defaultValue("retention.max_backups"));
        assertEquals(0, defaultValue("retention.max_age_days"));
        assertEquals(0L, defaultValue("retention.max_total_size_gib"));
    }

    @Test void exposesOnlySupportedBackupCreationModes() {
        var creationMode = configValue("backup.creation_mode");
        assertTrue(creationMode.getSpec().test("LOCAL_FIRST"));
        assertTrue(creationMode.getSpec().test("REMOTE_ONLY"));
        assertFalse(creationMode.getSpec().test("STREAMING"));
    }

    @Test void zeroDisablesIntegerRetentionLimitsAndNegativeValuesAreRejected() {
        assertTrue(configValue("retention.max_backups").getSpec().test(0));
        assertFalse(configValue("retention.max_backups").getSpec().test(-1));
        assertTrue(configValue("retention.max_age_days").getSpec().test(0));
        assertFalse(configValue("retention.max_age_days").getSpec().test(-1));
        assertTrue(configValue("retention.max_backups").getSpec().getComment().contains("zero disables"));
        assertFalse(configValue("retention.max_backups").getSpec().getComment().contains("Range: > 0"));
    }

    private static Object defaultValue(String path) {
        return ((ModConfigSpec.ConfigValue<?>) SmbModConfig.SPEC.getValues().get(path)).getDefault();
    }

    private static ModConfigSpec.ConfigValue<?> configValue(String path) {
        return (ModConfigSpec.ConfigValue<?>) SmbModConfig.SPEC.getValues().get(path);
    }
}
