package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.BackupCreationMode;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryConfigurationLoaderTest {
    @TempDir Path temp;
    private final RecoveryConfigurationLoader loader = new RecoveryConfigurationLoader();

    @Test void loadsExistingAddonGeneratedConfigurationShapeAndIgnoresUnrelatedTables() throws Exception {
        Path config = write("""
                [smb]
                host = "nas.example"
                port = 1445
                share = "backups"
                directory = "minecraft/server"
                domain = "WORKGROUP"
                username = "backup-user"
                password_env = "RECOVERY_SMB_PASSWORD"
                password = "direct-test-secret"

                [connection]
                connect_timeout_seconds = 25
                socket_timeout_seconds = 90
                require_signing = false
                require_encryption = true

                [backup]
                verification = "SHA256"
                delete_local_after_upload = true
                creation_mode = ["ignored by read-only recovery commands"]

                [ownership]
                enabled = "intentionally ignored for read operations"
                owner_id = ["not", "validated", "by", "inspection"]

                [retention]
                enabled = "intentionally ignored for read operations"
                max_backups = "also ignored"

                [unrelated.addon]
                setting = ["valid", "toml"]
                """);

        var loaded = loader.load(config);
        SmbAddonSettings settings = loaded.settings();
        assertEquals(config.toAbsolutePath().normalize(), loaded.path());
        assertEquals("nas.example", settings.host());
        assertEquals(1445, settings.port());
        assertEquals("backups", settings.share());
        assertEquals("minecraft/server", settings.directory());
        assertEquals("WORKGROUP", settings.domain());
        assertEquals("backup-user", settings.username());
        assertEquals("RECOVERY_SMB_PASSWORD", settings.passwordEnvironmentVariable());
        assertEquals("direct-test-secret", settings.password());
        assertEquals(25, settings.connectTimeoutSeconds());
        assertEquals(90, settings.socketTimeoutSeconds());
        assertFalse(settings.requireSigning());
        assertTrue(settings.requireEncryption());
        assertEquals(VerificationPolicy.SHA256, settings.verification());
        assertTrue(settings.deleteLocalAfterUpload());
        assertEquals(BackupCreationMode.LOCAL_FIRST, settings.creationMode());
        assertFalse(settings.retentionEnabled());
        assertFalse(settings.effectiveOwnershipEnabled(), "read-only recovery configuration does not activate creation settings");
    }

    @Test void missingValuesUseTheAddonConfigurationDefaults() throws Exception {
        SmbAddonSettings settings = loader.load(write("")).settings();
        assertEquals("", settings.host());
        assertEquals(445, settings.port());
        assertEquals("", settings.share());
        assertEquals("", settings.directory());
        assertEquals("", settings.domain());
        assertEquals("", settings.username());
        assertEquals("FTB_SMB_PASSWORD", settings.passwordEnvironmentVariable());
        assertEquals("", settings.password());
        assertEquals(10, settings.connectTimeoutSeconds());
        assertEquals(60, settings.socketTimeoutSeconds());
        assertTrue(settings.requireSigning());
        assertFalse(settings.requireEncryption());
        assertEquals(VerificationPolicy.SHA256, settings.verification());
        assertFalse(settings.deleteLocalAfterUpload());
    }

    @Test void missingUnreadableAndMalformedConfigurationHaveSafeErrors() throws Exception {
        var missing = assertThrows(RecoveryConfigurationLoader.ConfigurationException.class,
                () -> loader.load(temp.resolve("missing.toml")));
        assertTrue(missing.getMessage().contains("not found"));

        Path directory = Files.createDirectory(temp.resolve("directory.toml"));
        assertTrue(assertThrows(RecoveryConfigurationLoader.ConfigurationException.class,
                () -> loader.load(directory)).getMessage().contains("readable regular file"));

        Path malformed = write("[smb\nhost = \"DO_NOT_PRINT_THIS_SECRET");
        var invalid = assertThrows(RecoveryConfigurationLoader.ConfigurationException.class, () -> loader.load(malformed));
        assertTrue(invalid.getMessage().contains("malformed TOML"));
        assertFalse(invalid.getMessage().contains("DO_NOT_PRINT_THIS_SECRET"));
    }

    @Test void rejectsWrongTypesAndOutOfRangeRelevantSettingsWithoutEchoingValues() throws Exception {
        Path wrongType = write("[smb]\nport = \"SECRET_VALUE\"\n");
        var wrong = assertThrows(RecoveryConfigurationLoader.ConfigurationException.class, () -> loader.load(wrongType));
        assertTrue(wrong.getMessage().contains("smb.port"));
        assertFalse(wrong.getMessage().contains("SECRET_VALUE"));

        Path outOfRange = write("[connection]\nconnect_timeout_seconds = 3601\n");
        assertTrue(assertThrows(RecoveryConfigurationLoader.ConfigurationException.class,
                () -> loader.load(outOfRange)).getMessage().contains("connect_timeout_seconds"));

        Path invalidVerification = write("[backup]\nverification = \"unsafe-value\"\n");
        assertTrue(assertThrows(RecoveryConfigurationLoader.ConfigurationException.class,
                () -> loader.load(invalidVerification)).getMessage().contains("backup.verification"));
    }

    @Test void reusesExistingEnvironmentPrecedenceAndDirectPasswordFallback() throws Exception {
        SmbAddonSettings settings = loader.load(write("""
                [smb]
                host = "nas"
                share = "share"
                username = "user"
                password_env = "RECOVERY_PASSWORD"
                password = "direct-secret"
                """)).settings();

        assertEquals("environment-secret", settings.toSmbConfiguration(name -> "environment-secret").password());
        assertEquals(" ", settings.toSmbConfiguration(name -> " ").password());
        assertEquals("direct-secret", settings.toSmbConfiguration(name -> "").password());

        SmbAddonSettings environmentDisabled = loader.load(write("""
                [smb]
                host = "nas"
                share = "share"
                username = "user"
                password_env = ""
                password = "direct-secret"
                """)).settings();
        assertEquals("direct-secret", environmentDisabled.toSmbConfiguration(name -> {
            fail("Environment lookup must be disabled when password_env is empty");
            return null;
        }).password());

        SmbAddonSettings whitespacePassword = loader.load(write("""
                [smb]
                host = "nas"
                share = "share"
                username = "user"
                password_env = "RECOVERY_PASSWORD"
                password = "   "
                """)).settings();
        assertEquals("   ", whitespacePassword.toSmbConfiguration(name -> "").password());
    }

    @Test void missingCredentialsAreLazyAndNeverIncludedInSafeErrorText() throws Exception {
        SmbAddonSettings settings = loader.load(write("""
                [smb]
                host = "nas"
                share = "share"
                username = "user"
                password_env = "RECOVERY_PASSWORD"
                """)).settings();
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> settings.toSmbConfiguration(name -> ""));
        assertTrue(error.getMessage().contains("SMB password is unavailable"));
        assertFalse(error.getMessage().contains("SECRET"));
        assertFalse(settings.toString().contains("direct-secret"));
    }

    @Test void exitCodeCategoriesAreStable() {
        assertEquals(0, RecoveryExitCode.SUCCESS.value());
        assertEquals(2, RecoveryExitCode.ARGUMENTS_OR_CONFIGURATION.value());
        assertEquals(3, RecoveryExitCode.CREDENTIALS_OR_AUTHENTICATION.value());
        assertEquals(4, RecoveryExitCode.STORAGE_FAILURE.value());
        assertEquals(5, RecoveryExitCode.SELECTION_OR_OWNERSHIP_FAILURE.value());
        assertEquals(6, RecoveryExitCode.INTEGRITY_OR_ARCHIVE_FAILURE.value());
        assertEquals(7, RecoveryExitCode.LOCAL_PREPARATION_OR_EXTRACTION_FAILURE.value());
        assertEquals(8, RecoveryExitCode.CLEANUP_FAILURE.value());
    }

    private Path write(String content) throws Exception {
        Path path = temp.resolve("ftbbackupssmb.toml");
        Files.writeString(path, content);
        return path;
    }
}
