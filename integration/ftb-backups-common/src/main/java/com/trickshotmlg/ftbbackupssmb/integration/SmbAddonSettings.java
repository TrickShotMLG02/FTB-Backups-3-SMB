package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import com.trickshotmlg.ftbbackupssmb.backup.BackupOptions;
import com.trickshotmlg.ftbbackupssmb.backup.VerificationPolicy;
import com.trickshotmlg.ftbbackupssmb.backup.RetentionPolicy;
import com.trickshotmlg.ftbbackupssmb.smb.SmbConfiguration;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/** Immutable SMB settings snapshot for one backup operation; direct passwords are redacted from its string form. */
public record SmbAddonSettings(
        String host,
        int port,
        String share,
        String directory,
        String domain,
        String username,
        String passwordEnvironmentVariable,
        String password,
        int connectTimeoutSeconds,
        int socketTimeoutSeconds,
        boolean requireSigning,
        boolean requireEncryption,
        VerificationPolicy verification,
        boolean deleteLocalAfterUpload,
        boolean ownershipRegistrationEnabled, String ownershipOwnerId,
        boolean retentionEnabled, String retentionOwnerId, int retentionMaxBackups,
        int retentionMaxAgeDays, long retentionMaxTotalSizeGib,
        BackupCreationMode creationMode) {

    public SmbAddonSettings(String host, int port, String share, String directory, String domain, String username,
            String passwordEnvironmentVariable, String password, int connectTimeoutSeconds, int socketTimeoutSeconds,
            boolean requireSigning, boolean requireEncryption, VerificationPolicy verification, boolean deleteLocalAfterUpload) {
        this(host, port, share, directory, domain, username, passwordEnvironmentVariable, password, connectTimeoutSeconds,
                socketTimeoutSeconds, requireSigning, requireEncryption, verification, deleteLocalAfterUpload,
                false, "", false, "", 20, 0, 0, BackupCreationMode.LOCAL_FIRST);
    }

    /** Compatibility constructor for callers using the v0.3.x retention-only settings shape. */
    public SmbAddonSettings(String host, int port, String share, String directory, String domain, String username,
            String passwordEnvironmentVariable, String password, int connectTimeoutSeconds, int socketTimeoutSeconds,
            boolean requireSigning, boolean requireEncryption, VerificationPolicy verification, boolean deleteLocalAfterUpload,
            boolean retentionEnabled, String retentionOwnerId, int retentionMaxBackups,
            int retentionMaxAgeDays, long retentionMaxTotalSizeGib) {
        this(host, port, share, directory, domain, username, passwordEnvironmentVariable, password, connectTimeoutSeconds,
                socketTimeoutSeconds, requireSigning, requireEncryption, verification, deleteLocalAfterUpload,
                false, "", retentionEnabled, retentionOwnerId, retentionMaxBackups, retentionMaxAgeDays, retentionMaxTotalSizeGib,
                BackupCreationMode.LOCAL_FIRST);
    }

    /** Compatibility constructor for callers using independent ownership without an explicit creation mode. */
    public SmbAddonSettings(String host, int port, String share, String directory, String domain, String username,
            String passwordEnvironmentVariable, String password, int connectTimeoutSeconds, int socketTimeoutSeconds,
            boolean requireSigning, boolean requireEncryption, VerificationPolicy verification, boolean deleteLocalAfterUpload,
            boolean ownershipRegistrationEnabled, String ownershipOwnerId, boolean retentionEnabled, String retentionOwnerId,
            int retentionMaxBackups, int retentionMaxAgeDays, long retentionMaxTotalSizeGib) {
        this(host, port, share, directory, domain, username, passwordEnvironmentVariable, password, connectTimeoutSeconds,
                socketTimeoutSeconds, requireSigning, requireEncryption, verification, deleteLocalAfterUpload,
                ownershipRegistrationEnabled, ownershipOwnerId, retentionEnabled, retentionOwnerId, retentionMaxBackups,
                retentionMaxAgeDays, retentionMaxTotalSizeGib, BackupCreationMode.LOCAL_FIRST);
    }

    public SmbAddonSettings {
        Objects.requireNonNull(host);
        Objects.requireNonNull(share);
        Objects.requireNonNull(directory);
        Objects.requireNonNull(domain);
        Objects.requireNonNull(username);
        Objects.requireNonNull(passwordEnvironmentVariable);
        Objects.requireNonNull(password);
        Objects.requireNonNull(verification);
        Objects.requireNonNull(ownershipOwnerId);
        Objects.requireNonNull(retentionOwnerId);
        Objects.requireNonNull(creationMode);
        if (port < 1 || port > 65535) throw new IllegalArgumentException("SMB port must be between 1 and 65535");
        if (connectTimeoutSeconds < 1 || socketTimeoutSeconds < 1) throw new IllegalArgumentException("SMB timeouts must be positive");
    }

    /** Resolves credentials only when the SMB plugin is used, without exposing the secret in errors. */
    public SmbConfiguration toSmbConfiguration(Function<String, String> environment) {
        Objects.requireNonNull(environment);
        String checkedHost = required(host, "smb.host");
        String checkedShare = required(share, "smb.share");
        String checkedUsername = required(username, "smb.username");
        String resolvedPassword = password;
        if (!passwordEnvironmentVariable.isEmpty()) {
            if (!passwordEnvironmentVariable.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalStateException("smb.password_env must be a valid environment variable name or empty");
            }
            String environmentPassword = environment.apply(passwordEnvironmentVariable);
            if (environmentPassword != null && !environmentPassword.isEmpty()) {
                resolvedPassword = environmentPassword;
            }
        }
        if (resolvedPassword.isEmpty()) {
            String hint = passwordEnvironmentVariable.isEmpty()
                    ? "configure smb.password"
                    : "set environment variable " + passwordEnvironmentVariable + " or configure smb.password";
            throw new IllegalStateException("SMB password is unavailable; " + hint);
        }

        RemotePath remoteDirectory;
        try {
            remoteDirectory = RemotePath.of(directory);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("smb.directory must be a valid relative share path", e);
        }
        return new SmbConfiguration(checkedHost, port, checkedShare, remoteDirectory, checkedUsername, resolvedPassword,
                domain, Duration.ofSeconds(connectTimeoutSeconds), Duration.ofSeconds(socketTimeoutSeconds),
                requireSigning, requireEncryption);
    }

    public BackupOptions backupOptions() {
        return new BackupOptions(6, verification, ExtractionLimits.defaults());
    }

    public BackupOptions backupOptions(int compressionLevel) {
        return new BackupOptions(compressionLevel, verification, ExtractionLimits.defaults());
    }

    /** Validates all mode-specific requirements before remote staging or publication can begin. */
    public String validateRemoteOnlyConfiguration() {
        if (creationMode != BackupCreationMode.REMOTE_ONLY)
            throw new IllegalStateException("backup.creation_mode must be REMOTE_ONLY for this operation");
        String ownerId = validatedEffectiveOwnerId();
        retentionPolicy();
        return ownerId;
    }

    /** True when either independent ownership registration or legacy retention requires managed records. */
    public boolean effectiveOwnershipEnabled() {
        return ownershipRegistrationEnabled || retentionEnabled;
    }

    /** Resolves the one canonical owner ID shared by ownership registration and retention. */
    public String effectiveOwnerId() {
        if (!effectiveOwnershipEnabled()) return null;
        String ownershipId = canonicalOwnerId(ownershipOwnerId, "ownership.owner_id");
        String legacyId = canonicalOwnerId(retentionOwnerId, "retention.owner_id");
        if (ownershipId != null && legacyId != null && !ownershipId.equals(legacyId)) {
            throw new IllegalStateException("ownership.owner_id and retention.owner_id identify different owners");
        }
        String effective = ownershipId != null ? ownershipId : legacyId;
        if (effective == null) throw new IllegalStateException("Configure ownership.owner_id or retention.owner_id when ownership or retention is enabled");
        return effective;
    }

    /** Validates and canonicalizes an owner ID without requiring any retention limit to be active. */
    public String validatedEffectiveOwnerId() {
        String effective = effectiveOwnerId();
        if (effective == null) throw new IllegalStateException("Remote ownership registration is disabled");
        if (verification != VerificationPolicy.SHA256) {
            throw new IllegalStateException("ownership.enabled requires backup.verification = SHA256");
        }
        return effective;
    }

    /** Validates retention limits only when retention is enabled. */
    public RetentionPolicy retentionPolicy() {
        if (!retentionEnabled) return null;
        if (verification != VerificationPolicy.SHA256) throw new IllegalStateException("retention.enabled requires backup.verification = SHA256");
        RetentionPolicy policy = new RetentionPolicy(effectiveOwnerId(), retentionMaxBackups, retentionMaxAgeDays, retentionMaxTotalSizeGib);
        policy.maxTotalBytes();
        return policy;
    }

    private static String canonicalOwnerId(String value, String setting) {
        if (value.isEmpty()) return null;
        try {
            return new RetentionPolicy(value, 1, 0, 0).ownerId();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException(setting + " must be a valid portable owner identifier", invalid);
        }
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

    /** Configured share-relative directory used as the remote archive namespace. */
    public RemotePath directoryPath() { return RemotePath.of(directory); }

    private static String required(String value, String key) {
        if (value.isBlank()) throw new IllegalStateException("Configure " + key + " before using the SMB archival plugin");
        return value;
    }

    @Override
    public String toString() {
        return "SmbAddonSettings[host=" + host + ", port=" + port + ", share=" + share + ", directory=" + directory
                + ", username=" + username + ", passwordEnvironmentVariable=" + passwordEnvironmentVariable
                + ", password=<redacted>, credentials=<redacted>, deleteLocalAfterUpload=" + deleteLocalAfterUpload
                + ", creationMode=" + creationMode + "]";
    }
}
