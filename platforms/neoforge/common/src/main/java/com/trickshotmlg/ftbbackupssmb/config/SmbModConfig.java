package com.trickshotmlg.ftbbackupssmb.config;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.BackupCreationMode;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import net.neoforged.neoforge.common.ModConfigSpec;

/** NeoForge configuration values. The COMMON config type is not synchronized to connected clients. */
public final class SmbModConfig {
    public static final ModConfigSpec SPEC;
    private static final ModConfigSpec.ConfigValue<String> HOST;
    private static final ModConfigSpec.IntValue PORT;
    private static final ModConfigSpec.ConfigValue<String> SHARE;
    private static final ModConfigSpec.ConfigValue<String> DIRECTORY;
    private static final ModConfigSpec.ConfigValue<String> DOMAIN;
    private static final ModConfigSpec.ConfigValue<String> USERNAME;
    private static final ModConfigSpec.ConfigValue<String> PASSWORD_ENV;
    private static final ModConfigSpec.ConfigValue<String> PASSWORD;
    private static final ModConfigSpec.IntValue CONNECT_TIMEOUT;
    private static final ModConfigSpec.IntValue SOCKET_TIMEOUT;
    private static final ModConfigSpec.BooleanValue REQUIRE_SIGNING;
    private static final ModConfigSpec.BooleanValue REQUIRE_ENCRYPTION;
    private static final ModConfigSpec.ConfigValue<String> VERIFICATION;
    private static final ModConfigSpec.ConfigValue<String> CREATION_MODE;
    private static final ModConfigSpec.BooleanValue DELETE_LOCAL_AFTER_UPLOAD;
    private static final ModConfigSpec.BooleanValue OWNERSHIP_ENABLED;
    private static final ModConfigSpec.ConfigValue<String> OWNERSHIP_OWNER;
    private static final ModConfigSpec.BooleanValue RETENTION_ENABLED;
    private static final ModConfigSpec.ConfigValue<String> RETENTION_OWNER;
    private static final ModConfigSpec.ConfigValue<Integer> RETENTION_COUNT;
    private static final ModConfigSpec.ConfigValue<Integer> RETENTION_AGE;
    private static final ModConfigSpec.LongValue RETENTION_SIZE;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        builder.push("smb");
        HOST = builder.comment("SMB hostname or IP address. Required when the SMB plugin is selected.").define("host", "");
        PORT = builder.comment("SMB server port.").defineInRange("port", 445, 1, 65535);
        SHARE = builder.comment("Name of the SMB share.").define("share", "");
        DIRECTORY = builder.comment("Optional directory within the share; empty means the share root.").define("directory", "");
        DOMAIN = builder.comment("Optional SMB authentication domain.").define("domain", "");
        USERNAME = builder.comment("SMB authentication username.").define("username", "");
        PASSWORD_ENV = builder.comment("Environment variable containing the SMB password; its value is never written to this file.")
                .define("password_env", "FTB_SMB_PASSWORD");
        PASSWORD = builder.comment("SMB password stored in plaintext in this server-local configuration file. Prefer password_env where possible.")
                .define("password", "");
        builder.pop();

        builder.push("connection");
        CONNECT_TIMEOUT = builder.comment("Maximum time in seconds to establish an SMB connection.")
                .defineInRange("connect_timeout_seconds", 10, 1, 3600);
        SOCKET_TIMEOUT = builder.comment("Maximum time in seconds for SMB socket operations.")
                .defineInRange("socket_timeout_seconds", 60, 1, 3600);
        REQUIRE_SIGNING = builder.comment("Require SMB message signing.").define("require_signing", true);
        REQUIRE_ENCRYPTION = builder.comment("Require SMB transport encryption.").define("require_encryption", false);
        builder.pop();

        builder.push("backup");
        CREATION_MODE = builder.comment("Backup creation path: LOCAL_FIRST preserves the FTB local ZIP workflow; REMOTE_ONLY streams the ZIP directly to SMB and requires SHA256 plus managed ownership.")
                .defineInList("creation_mode", BackupCreationMode.LOCAL_FIRST.name(),
                        java.util.Arrays.stream(BackupCreationMode.values()).map(Enum::name).toList());
        VERIFICATION = builder.comment("Remote verification policy: NONE, SIZE or SHA256.")
                .defineInList("verification", VerificationPolicy.SHA256.name(),
                java.util.Arrays.stream(VerificationPolicy.values()).map(Enum::name).toList());
        DELETE_LOCAL_AFTER_UPLOAD = builder.comment("Delete the local archive only after SHA-256 verified publication and confirmed managed ownership. Ownership must be enabled; retention is not required.")
                .define("delete_local_after_upload", false);
        builder.pop();
        builder.push("ownership");
        OWNERSHIP_ENABLED = builder.comment("Register verified remote archives as managed backups. Independent from automatic retention.")
                .define("enabled", false);
        OWNERSHIP_OWNER = builder.comment("Preferred stable owner ID for managed backups; retained remote records are never migrated when this changes.")
                .define("owner_id", "");
        builder.pop();
        builder.push("retention");
        RETENTION_ENABLED = builder.comment("Enable remote pruning after ownership registration. Also enables ownership for legacy configurations.")
                .define("enabled", false);
        RETENTION_OWNER = builder.comment("Legacy owner ID fallback for ownership.owner_id; also retained for existing configurations.")
                .define("owner_id", "");
        RETENTION_COUNT = builder.comment("Maximum managed remote backups; must be 0 or greater, and zero disables this limit.")
                .define("max_backups", 20, value -> value instanceof Integer number && number >= 0);
        RETENTION_AGE = builder.comment("Maximum managed backup age in 24-hour days; must be 0 or greater, and zero disables this limit.")
                .define("max_age_days", 0, value -> value instanceof Integer number && number >= 0);
        RETENTION_SIZE = builder.comment("Maximum combined managed archive size in GiB; zero disables this limit.")
                .defineInRange("max_total_size_gib", 0L, 0L, Long.MAX_VALUE);
        builder.pop();
        SPEC = builder.build();
    }

    private SmbModConfig() { }

    /** Captures the current values so a running backup uses one immutable configuration snapshot. */
    public static SmbAddonSettings snapshot() {
        VerificationPolicy verification;
        BackupCreationMode creationMode;
        try {
            verification = VerificationPolicy.valueOf(VERIFICATION.get());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("backup.verification must be NONE, SIZE or SHA256", e);
        }
        try {
            creationMode = BackupCreationMode.valueOf(CREATION_MODE.get());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("backup.creation_mode must be LOCAL_FIRST or REMOTE_ONLY", e);
        }
        return new SmbAddonSettings(HOST.get(), PORT.get(), SHARE.get(), DIRECTORY.get(), DOMAIN.get(), USERNAME.get(),
                PASSWORD_ENV.get(), PASSWORD.get(), CONNECT_TIMEOUT.get(), SOCKET_TIMEOUT.get(), REQUIRE_SIGNING.get(),
                REQUIRE_ENCRYPTION.get(), verification, DELETE_LOCAL_AFTER_UPLOAD.get(), OWNERSHIP_ENABLED.get(),
                OWNERSHIP_OWNER.get(), RETENTION_ENABLED.get(),
                RETENTION_OWNER.get(), RETENTION_COUNT.get(), RETENTION_AGE.get(), RETENTION_SIZE.get(), creationMode);
    }
}
