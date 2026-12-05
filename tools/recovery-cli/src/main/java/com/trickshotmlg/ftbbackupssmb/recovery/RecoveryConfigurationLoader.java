package com.trickshotmlg.ftbbackupssmb.recovery;

import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.integration.SmbAddonSettings;
import org.tomlj.Toml;
import org.tomlj.TomlParseResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/** Reads the addon's TOML settings without loading Minecraft, NeoForge or modifying the source file. */
public final class RecoveryConfigurationLoader {
    public LoadedConfiguration load(Path configPath) throws ConfigurationException {
        Objects.requireNonNull(configPath);
        Path path = configPath.toAbsolutePath().normalize();
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS))
            throw new ConfigurationException("Configuration file was not found: " + safePath(path));
        if (!Files.isRegularFile(path) || !Files.isReadable(path))
            throw new ConfigurationException("Configuration file is not a readable regular file: " + safePath(path));

        TomlParseResult parsed;
        try { parsed = Toml.parse(path); }
        catch (IOException | RuntimeException failure) {
            throw new ConfigurationException("Configuration file could not be read: " + safePath(path));
        }
        if (parsed.hasErrors())
            throw new ConfigurationException("Configuration file contains malformed TOML: " + safePath(path));

        try {
            String host = string(parsed, "smb.host", "");
            int port = integer(parsed, "smb.port", 445, 1, 65535);
            String share = string(parsed, "smb.share", "");
            String directory = string(parsed, "smb.directory", "");
            String domain = string(parsed, "smb.domain", "");
            String username = string(parsed, "smb.username", "");
            String passwordEnvironment = string(parsed, "smb.password_env", "FTB_SMB_PASSWORD");
            String password = string(parsed, "smb.password", "");
            int connectTimeout = integer(parsed, "connection.connect_timeout_seconds", 10, 1, 3600);
            int socketTimeout = integer(parsed, "connection.socket_timeout_seconds", 60, 1, 3600);
            boolean signing = bool(parsed, "connection.require_signing", true);
            boolean encryption = bool(parsed, "connection.require_encryption", false);
            VerificationPolicy verification = verification(parsed);
            boolean deleteLocal = bool(parsed, "backup.delete_local_after_upload", false);

            // Retention is intentionally kept disabled in this read-oriented utility snapshot. Invalid optional
            // retention values must not prevent inventory, inspection, verification or recovery preparation.
            SmbAddonSettings settings = new SmbAddonSettings(host, port, share, directory, domain, username,
                    passwordEnvironment, password, connectTimeout, socketTimeout, signing, encryption,
                    verification, deleteLocal);
            return new LoadedConfiguration(path, settings);
        } catch (ConfigurationException invalid) {
            throw invalid;
        } catch (RuntimeException invalid) {
            throw new ConfigurationException("An SMB or connection setting is invalid in " + safePath(path));
        }
    }

    private static String safePath(Path path) {
        StringBuilder safe = new StringBuilder();
        path.toString().codePoints().limit(512).forEach(codePoint ->
                safe.appendCodePoint(Character.isISOControl(codePoint) ? '?' : codePoint));
        return safe.toString();
    }

    private static String string(TomlParseResult parsed, String key, String defaultValue) throws ConfigurationException {
        try { return parsed.getString(key, () -> defaultValue); }
        catch (RuntimeException invalid) { throw invalidSetting(key); }
    }

    private static int integer(TomlParseResult parsed, String key, int defaultValue, int minimum, int maximum)
            throws ConfigurationException {
        long value;
        try { value = parsed.getLong(key, () -> (long) defaultValue); }
        catch (RuntimeException invalid) { throw invalidSetting(key); }
        if (value < minimum || value > maximum) throw invalidSetting(key);
        return Math.toIntExact(value);
    }

    private static boolean bool(TomlParseResult parsed, String key, boolean defaultValue) throws ConfigurationException {
        try { return parsed.getBoolean(key, () -> defaultValue); }
        catch (RuntimeException invalid) { throw invalidSetting(key); }
    }

    private static VerificationPolicy verification(TomlParseResult parsed) throws ConfigurationException {
        String value = string(parsed, "backup.verification", VerificationPolicy.SHA256.name());
        try { return VerificationPolicy.valueOf(value); }
        catch (IllegalArgumentException invalid) { throw invalidSetting("backup.verification"); }
    }

    private static ConfigurationException invalidSetting(String key) {
        return new ConfigurationException("Invalid value or type for configuration setting " + key);
    }

    public record LoadedConfiguration(Path path, SmbAddonSettings settings) {
        public LoadedConfiguration {
            Objects.requireNonNull(path);
            Objects.requireNonNull(settings);
        }
    }

    public static final class ConfigurationException extends Exception {
        ConfigurationException(String message) { super(message); }
    }
}
