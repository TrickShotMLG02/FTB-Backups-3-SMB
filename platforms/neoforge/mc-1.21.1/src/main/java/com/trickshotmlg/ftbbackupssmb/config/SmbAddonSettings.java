package com.trickshotmlg.ftbbackupssmb.config;

import com.trickshotmlg.ftbbackupssmb.backup.BackupOptions;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/** Immutable settings snapshot used for one archival operation. It stores an environment variable name, not a password. */
public record SmbAddonSettings(
        String host,
        int port,
        String share,
        String directory,
        String domain,
        String username,
        String passwordEnvironmentVariable,
        int connectTimeoutSeconds,
        int socketTimeoutSeconds,
        boolean requireSigning,
        boolean requireEncryption,
        VerificationPolicy verification) {

    public SmbAddonSettings {
        Objects.requireNonNull(host);
        Objects.requireNonNull(share);
        Objects.requireNonNull(directory);
        Objects.requireNonNull(domain);
        Objects.requireNonNull(username);
        Objects.requireNonNull(passwordEnvironmentVariable);
        Objects.requireNonNull(verification);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("SMB port must be between 1 and 65535");
        if (connectTimeoutSeconds < 1 || socketTimeoutSeconds < 1) throw new IllegalArgumentException("SMB timeouts must be positive");
    }

    /** Resolves credentials only when the plugin is used, without including secret values in errors. */
    public SmbConfiguration toSmbConfiguration(Function<String, String> environment) {
        Objects.requireNonNull(environment);
        String checkedHost = required(host, "smb.host");
        String checkedShare = required(share, "smb.share");
        String checkedUsername = required(username, "smb.username");
        String variable = required(passwordEnvironmentVariable, "smb.password_env");
        if (!variable.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalStateException("smb.password_env must be a valid environment variable name");
        }
        String password = environment.apply(variable);
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException("SMB password is unavailable; set environment variable " + variable);
        }

        RemotePath remoteDirectory;
        try {
            remoteDirectory = RemotePath.of(directory);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("smb.directory must be a valid relative share path", e);
        }
        return new SmbConfiguration(checkedHost, port, checkedShare, remoteDirectory, checkedUsername, password,
                domain, Duration.ofSeconds(connectTimeoutSeconds), Duration.ofSeconds(socketTimeoutSeconds),
                requireSigning, requireEncryption);
    }

    public BackupOptions backupOptions() {
        return new BackupOptions(6, verification, com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits.defaults());
    }

    public RemotePath remotePath(String fileName) {
        try {
            RemotePath path = RemotePath.of(fileName);
            if (path.segments().size() != 1) throw new IllegalArgumentException("Expected a leaf filename");
            return path;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("The FTB backup filename must be a single valid remote path", e);
        }
    }

    private static String required(String value, String key) {
        if (value.isBlank()) throw new IllegalStateException("Configure " + key + " before using the SMB archival plugin");
        return value;
    }

    @Override
    public String toString() {
        return "SmbAddonSettings[host=" + host + ", port=" + port + ", share=" + share + ", directory=" + directory
                + ", username=" + username + ", passwordEnvironmentVariable=" + passwordEnvironmentVariable
                + ", credentials=<environment supplied>]";
    }
}
