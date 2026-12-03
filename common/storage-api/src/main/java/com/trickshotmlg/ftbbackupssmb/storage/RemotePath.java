package com.trickshotmlg.ftbbackupssmb.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** A normalized relative path within a storage's configured root. */
public final class RemotePath {
    private final List<String> segments;

    private RemotePath(List<String> segments) { this.segments = List.copyOf(segments); }

    /** Parses slash or backslash separated relative paths; empty input denotes the root. */
    public static RemotePath of(String value) {
        Objects.requireNonNull(value, "value");
        if (value.isEmpty()) return new RemotePath(List.of());
        if (value.startsWith("/") || value.startsWith("\\") || value.matches("^[A-Za-z]:.*"))
            throw new IllegalArgumentException("Remote path must be relative");
        String[] parts = value.replace('\\', '/').split("/", -1);
        List<String> normalized = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf(':') >= 0 || part.indexOf('\0') >= 0)
                throw new IllegalArgumentException("Invalid remote path segment");
            normalized.add(part);
        }
        return new RemotePath(normalized);
    }

    public boolean isRoot() { return segments.isEmpty(); }
    public List<String> segments() { return segments; }
    /** Returns the parent, or empty for the storage root. */
    public Optional<RemotePath> parent() { return segments.isEmpty() ? Optional.empty() : Optional.of(new RemotePath(segments.subList(0, segments.size()-1))); }
    /** Resolves a relative path below this path and rejects absolute or escaping input. */
    public RemotePath resolve(String relative) {
        RemotePath child=of(relative);
        List<String> combined=new ArrayList<>(segments); combined.addAll(child.segments);
        return new RemotePath(combined);
    }
    /** Returns the path using the backend-independent forward slash separator. */
    public String toString() { return String.join("/", segments); }
    @Override public boolean equals(Object other) { return other instanceof RemotePath p && segments.equals(p.segments); }
    @Override public int hashCode() { return segments.hashCode(); }
}
