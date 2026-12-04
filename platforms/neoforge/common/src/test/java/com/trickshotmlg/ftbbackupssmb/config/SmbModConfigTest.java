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
        assertEquals(VerificationPolicy.SHA256.name(), defaultValue("backup.verification"));
        assertEquals(false, defaultValue("backup.delete_local_after_upload"));
    }

    private static Object defaultValue(String path) {
        return ((ModConfigSpec.ConfigValue<?>) SmbModConfig.SPEC.getValues().get(path)).getDefault();
    }
}
