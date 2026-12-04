package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** Persists strict versioned ownership records beneath an archive directory. Borrows and never closes storage. */
public final class BackupOwnershipStore {
    private static final int MAX_RECORD_BYTES = 4096;
    private final Storage storage;
    private final RemotePath archiveDirectory;
    private final String owner;

    public BackupOwnershipStore(Storage storage, RemotePath archiveDirectory, String ownerId) {
        this.storage = Objects.requireNonNull(storage);
        this.archiveDirectory = Objects.requireNonNull(archiveDirectory);
        this.owner = new RetentionPolicy(ownerId, 1, 0, 0).ownerId();
    }

    /** Publishes metadata only after the caller has verified and finalized the associated archive. Never overwrites. */
    public void publish(ManagedBackup record) throws IOException {
        validateOwner(record);
        RemotePath directory = ownerDirectory();
        storage.createDirectories(directory);
        RemotePath target = recordPath(directory, record.archive());
        if (storage.exists(target)) throw new StorageException(StorageException.Kind.ALREADY_EXISTS, "Backup ownership record already exists", null);
        RemotePath temporary = directory.resolve("." + UUID.randomUUID() + ".record.part");
        Exception primary = null;
        try {
            byte[] data = encode(record);
            try (OutputStream output = storage.openOutput(temporary, false)) { output.write(data); }
            storage.move(temporary, target, false);
        } catch (IOException | RuntimeException failure) {
            primary = failure;
            throw failure;
        } finally {
            try { if (storage.exists(temporary)) storage.delete(temporary); }
            catch (Exception cleanup) { if (primary != null) primary.addSuppressed(cleanup); else if (cleanup instanceof IOException io) throw io; else throw cleanup; }
        }
    }

    /** Reads one record, returning empty only when the record itself is absent. */
    public Optional<ManagedBackup> read(RemotePath archive) throws IOException {
        RemotePath path = recordPath(ownerDirectory(), archive);
        Optional<FileMetadata> metadata = storage.metadata(path);
        if (metadata.isEmpty()) return Optional.empty();
        if (metadata.get().directory() || metadata.get().size() > MAX_RECORD_BYTES) throw new IOException("Invalid or oversized ownership record");
        try (InputStream input = storage.openInput(path)) {
            byte[] bytes = input.readNBytes(MAX_RECORD_BYTES + 1);
            if (bytes.length > MAX_RECORD_BYTES || input.read() != -1) throw new IOException("Ownership record exceeds size limit");
            ManagedBackup record = decode(bytes);
            validateOwner(record);
            if (!record.archive().equals(archive) || !path.equals(recordPath(ownerDirectory(), record.archive()))) throw new IOException("Ownership record identity mismatch");
            return Optional.of(record);
        }
    }

    /** Returns a complete validated owner inventory; any malformed record or enumeration failure aborts the scan. */
    public List<ManagedBackup> list() throws IOException {
        RemotePath directory = ownerDirectory();
        if (!storage.exists(directory)) return List.of();
        Map<RemotePath, ManagedBackup> found = new HashMap<>();
        for (FileMetadata entry : storage.list(directory)) {
            String filename = entry.path().segments().get(entry.path().segments().size() - 1);
            if (filename.endsWith(".part") || filename.startsWith(".")) continue;
            if (!filename.endsWith(".record") || entry.directory()) throw new IOException("Unexpected entry in ownership metadata directory");
            if (entry.size() > MAX_RECORD_BYTES) throw new IOException("Oversized ownership record");
            RemotePath metadataPath = entry.path();
            ManagedBackup record = readRecordFile(metadataPath);
            if (!metadataPath.equals(recordPath(directory, record.archive()))) throw new IOException("Ownership record filename does not match archive identity");
            if (found.putIfAbsent(record.archive(), record) != null) throw new IOException("Conflicting ownership records for archive");
        }
        return found.values().stream().sorted(Comparator.comparing(ManagedBackup::completedAt).thenComparing(b -> b.archive().toString())).toList();
    }

    /** Validates every owner collection in this archive directory for cross-owner and filesystem aliases. */
    public List<ManagedBackup> allOwnerClaims() throws IOException {
        RemotePath namespace = archiveDirectory.resolve(".ftbbackupssmb");
        if (!storage.exists(namespace)) return List.of();
        List<ManagedBackup> claims = new ArrayList<>();
        for (FileMetadata entry : storage.list(namespace)) {
            if (!entry.directory()) throw new IOException("Invalid entry in ownership namespace");
            String id = entry.path().segments().get(entry.path().segments().size() - 1);
            RetentionPolicy policy;
            try { policy = new RetentionPolicy(id, 1, 0, 0); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid owner collection in metadata namespace", invalid); }
            if (!id.equals(policy.ownerId())) throw new IOException("Owner directory is not canonical lowercase ASCII");
            claims.addAll(new BackupOwnershipStore(storage, archiveDirectory, id).list());
        }
        Map<String, ManagedBackup> identities = new HashMap<>();
        for (ManagedBackup claim : claims) {
            String identity = claim.archive().toString().toLowerCase(Locale.ROOT).replaceAll("[ .]+$", "");
            ManagedBackup previous = identities.putIfAbsent(identity, claim);
            if (previous != null) throw new IOException("Conflicting or case-equivalent ownership claims for archive");
        }
        return List.copyOf(claims);
    }

    /** Best-effort read-only scan used by inventory; strict retention scans continue to fail closed. */
    static OwnershipScan scanAllOwnerClaims(Storage storage, RemotePath archiveDirectory) throws IOException {
        RemotePath namespace = archiveDirectory.resolve(".ftbbackupssmb");
        if (!storage.exists(namespace)) return new OwnershipScan(List.of(), List.of());
        List<ManagedBackup> claims = new ArrayList<>();
        List<OwnershipIssue> issues = new ArrayList<>();
        for (FileMetadata ownerEntry : storage.list(namespace)) {
            if (ownerEntry.path().segments().size() != namespace.segments().size() + 1
                    || ownerEntry.path().parent().filter(namespace::equals).isEmpty()) {
                issues.add(new OwnershipIssue(ownerEntry.path(), "Unexpected nested entry in ownership namespace"));
                continue;
            }
            if (!ownerEntry.directory()) {
                issues.add(new OwnershipIssue(ownerEntry.path(), "Unexpected file in ownership namespace"));
                continue;
            }
            String id = ownerEntry.path().segments().get(ownerEntry.path().segments().size() - 1);
            RetentionPolicy policy;
            try { policy = new RetentionPolicy(id, 1, 0, 0); }
            catch (IllegalArgumentException invalid) {
                issues.add(new OwnershipIssue(ownerEntry.path(), "Invalid owner collection: " + invalid.getMessage()));
                continue;
            }
            if (!id.equals(policy.ownerId())) {
                issues.add(new OwnershipIssue(ownerEntry.path(), "Owner directory is not canonical lowercase ASCII"));
                continue;
            }
            RemotePath ownerDirectory = ownerEntry.path();
            BackupOwnershipStore ownerStore = new BackupOwnershipStore(storage, archiveDirectory, id);
            List<FileMetadata> entries;
            try { entries = storage.list(ownerDirectory); }
            catch (IOException failure) {
                issues.add(issue(ownerDirectory, "Unable to enumerate ownership records: " + failure.getMessage(), failure));
                continue;
            }
            for (FileMetadata entry : entries) {
                if (entry.path().segments().size() != ownerDirectory.segments().size() + 1
                        || entry.path().parent().filter(ownerDirectory::equals).isEmpty()) {
                    issues.add(new OwnershipIssue(entry.path(), "Unexpected nested entry in ownership metadata directory"));
                    continue;
                }
                String filename = entry.path().segments().get(entry.path().segments().size() - 1);
                if (filename.endsWith(".part") || filename.startsWith(".")) continue;
                if (!filename.endsWith(".record") || entry.directory()) {
                    issues.add(new OwnershipIssue(entry.path(), "Unexpected entry in ownership metadata directory"));
                    continue;
                }
                try {
                    if (entry.size() > MAX_RECORD_BYTES) throw new IOException("Oversized ownership record");
                    ManagedBackup record = ownerStore.readRecordFile(entry.path());
                    if (!entry.path().equals(recordPath(ownerDirectory, record.archive())))
                        throw new IOException("Ownership record filename does not match archive identity");
                    claims.add(record);
                } catch (IOException | RuntimeException invalid) {
                    issues.add(issue(entry.path(), invalid.getMessage() == null
                            ? "Invalid ownership record" : invalid.getMessage(), invalid));
                }
            }
        }
        return new OwnershipScan(claims, issues);
    }

    private static OwnershipIssue issue(RemotePath path, String message, Throwable failure) {
        return new OwnershipIssue(path, message, failure instanceof StorageException storageFailure
                ? storageFailure.kind() : null);
    }
    record OwnershipIssue(RemotePath path, String message, StorageException.Kind storageFailure) {
        OwnershipIssue(RemotePath path, String message) { this(path, message, null); }
    }
    record OwnershipScan(List<ManagedBackup> claims, List<OwnershipIssue> issues) {
        OwnershipScan { claims = List.copyOf(claims); issues = List.copyOf(issues); }
    }

    /** Confirmed stale records remain visible so an executor can verify absence and remove only that record. */
    private ManagedBackup readRecordFile(RemotePath path) throws IOException {
        Optional<FileMetadata> metadata = storage.metadata(path);
        if (metadata.isEmpty() || metadata.get().directory() || metadata.get().size() > MAX_RECORD_BYTES) throw new IOException("Invalid ownership record metadata");
        try (InputStream input = storage.openInput(path)) {
            byte[] bytes = input.readNBytes(MAX_RECORD_BYTES + 1);
            if (bytes.length > MAX_RECORD_BYTES || input.read() != -1) throw new IOException("Ownership record exceeds size limit");
            ManagedBackup record = decode(bytes);
            validateOwner(record);
            return record;
        }
    }

    /** Removes only the selected ownership record; the referenced archive is never touched. */
    public void remove(RemotePath archive) throws IOException {
        Optional<ManagedBackup> existing = read(archive);
        if (existing.isPresent()) storage.delete(recordPath(ownerDirectory(), archive));
    }

    private RemotePath ownerDirectory() { return archiveDirectory.resolve(".ftbbackupssmb").resolve(owner); }
    private static RemotePath recordPath(RemotePath directory, RemotePath archive) {
        String name = archive.segments().size() == 1 ? archive.toString() : "";
        if (name.isEmpty()) throw new IllegalArgumentException("Archive must be a direct-child filename");
        return directory.resolve(sha256(name.getBytes(StandardCharsets.UTF_8)) + ".record");
    }
    private void validateOwner(ManagedBackup record) throws IOException {
        if (!owner.equalsIgnoreCase(record.ownerId())) throw new IOException("Ownership record belongs to a different owner");
        if (record.archive().segments().size() != 1) throw new IOException("Ownership record archive is outside configured directory");
    }

    private static byte[] encode(ManagedBackup record) {
        String text = "schemaVersion=1\nownerId=" + record.ownerId() + "\narchive="
                + Base64.getUrlEncoder().withoutPadding().encodeToString(record.archive().toString().getBytes(StandardCharsets.UTF_8))
                + "\ncompletedAt=" + record.completedAt() + "\nsizeBytes=" + record.size() + "\nsha256=" + record.sha256() + "\n";
        return text.getBytes(StandardCharsets.UTF_8);
    }
    private static ManagedBackup decode(byte[] bytes) throws IOException {
        String text = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = text.split("\\n", -1);
        if (lines.length != 7 || !lines[6].isEmpty()) throw new IOException("Malformed ownership record");
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 0; i < 6; i++) {
            int equals = lines[i].indexOf('=');
            if (equals <= 0 || fields.putIfAbsent(lines[i].substring(0, equals), lines[i].substring(equals + 1)) != null) throw new IOException("Malformed or duplicate ownership field");
        }
        if (!fields.keySet().equals(new LinkedHashSet<>(List.of("schemaVersion", "ownerId", "archive", "completedAt", "sizeBytes", "sha256")))) throw new IOException("Unexpected ownership fields");
        try {
            if (!"1".equals(fields.get("schemaVersion"))) throw new IOException("Unsupported ownership schema version");
            String archive = new String(Base64.getUrlDecoder().decode(fields.get("archive")), StandardCharsets.UTF_8);
            if (!Base64.getUrlEncoder().withoutPadding().encodeToString(archive.getBytes(StandardCharsets.UTF_8)).equals(fields.get("archive"))) throw new IOException("Noncanonical archive encoding");
            long size = Long.parseLong(fields.get("sizeBytes"));
            if (size < 0 || !fields.get("sizeBytes").equals(Long.toString(size))) throw new IOException("Invalid archive size");
            Instant completed = Instant.parse(fields.get("completedAt"));
            if (!completed.toString().equals(fields.get("completedAt"))) throw new IOException("Timestamp must be canonical UTC");
            return new ManagedBackup(fields.get("ownerId"), RemotePath.of(archive), completed, size, fields.get("sha256").toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) { throw new IOException("Invalid ownership record", e); }
    }
    private static String sha256(byte[] input) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input)); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
