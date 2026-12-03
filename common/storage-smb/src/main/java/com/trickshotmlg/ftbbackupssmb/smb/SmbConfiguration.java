package com.trickshotmlg.ftbbackupssmb.smb;

import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.time.Duration;
import java.util.Objects;

/** Immutable SMB connection settings. Passwords are never exposed by {@link #toString()}. */
public final class SmbConfiguration {
    private final String host, share, username, password, domain;
    private final int port;
    private final RemotePath directory;
    private final Duration connectTimeout, readTimeout;
    private final boolean signingRequired, encryptionRequired;

    public SmbConfiguration(String host, int port, String share, RemotePath directory, String username,
                            String password, String domain, Duration connectTimeout, Duration readTimeout,
                            boolean signingRequired, boolean encryptionRequired) {
        this.host = required(host, "host"); this.share = required(share, "share");
        this.username = required(username, "username"); this.password = Objects.requireNonNull(password, "password");
        this.domain = domain == null ? "" : domain;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("port must be between 1 and 65535");
        this.port = port; this.directory = Objects.requireNonNull(directory, "directory");
        this.connectTimeout = positive(connectTimeout, "connectTimeout");
        this.readTimeout = positive(readTimeout, "readTimeout");
        this.signingRequired = signingRequired; this.encryptionRequired = encryptionRequired;
    }

    private static String required(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.contains("/") || value.contains("\\")) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }
    private static Duration positive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) throw new IllegalArgumentException(name + " must be positive");
        if (value.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) throw new IllegalArgumentException(name + " exceeds the supported socket timeout range");
        return value;
    }
    public String host() { return host; } public int port() { return port; }
    public String share() { return share; } public RemotePath directory() { return directory; }
    public String username() { return username; } public String password() { return password; }
    public String domain() { return domain; } public Duration connectTimeout() { return connectTimeout; }
    public Duration readTimeout() { return readTimeout; } public boolean signingRequired() { return signingRequired; }
    public boolean encryptionRequired() { return encryptionRequired; }
    @Override public String toString() { return "SmbConfiguration[host=" + host + ", port=" + port + ", share=" + share + ", username=" + username + ", password=<redacted>]"; }
}
