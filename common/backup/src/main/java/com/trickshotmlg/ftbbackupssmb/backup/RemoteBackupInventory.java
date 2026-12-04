package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.IOException;
import java.util.*;

/**
 * Read-only discovery of direct-child ZIP archives. Storage is borrowed. Results include managed and unmanaged files;
 * only validated ownership records are exposed as ownership, and discovery never hashes archive contents.
 *
 * <p>Results are ordered by managed completion time descending, then remote modification time descending, then
 * case-insensitive and exact filename order. This coordinates with this process's publication and retention lock,
 * but is not an atomic snapshot against other processes or external SMB changes. The storage API reports directories,
 * sizes and timestamps, but does not expose a portable reparse-point or symbolic-link identity check.
 */
public final class RemoteBackupInventory {
    private final Storage storage;

    public RemoteBackupInventory(Storage storage) { this.storage = Objects.requireNonNull(storage); }

    /** Scans one configured archive directory without modifying remote files or metadata. */
    public RemoteBackupInventoryResult scan(RemotePath archiveDirectory) {
        Objects.requireNonNull(archiveDirectory);
        synchronized (BackupNamespaceLock.lockFor(archiveDirectory)) {
            List<RemoteBackupInventoryResult.Diagnostic> diagnostics = new ArrayList<>();
            List<FileMetadata> listing;
            try {
                if (!storage.exists(archiveDirectory)) return new RemoteBackupInventoryResult(List.of(), List.of(), true);
                listing = storage.list(archiveDirectory);
            }
            catch (IOException failure) {
                diagnostics.add(storageDiagnostic(archiveDirectory, failure));
                return new RemoteBackupInventoryResult(List.of(), diagnostics, false);
            }

            BackupOwnershipStore.OwnershipScan ownershipScan;
            boolean ownershipReadable = true;
            try { ownershipScan = BackupOwnershipStore.scanAllOwnerClaims(storage, archiveDirectory); }
            catch (IOException failure) {
                diagnostics.add(storageDiagnostic(archiveDirectory.resolve(".ftbbackupssmb"), failure));
                ownershipScan = new BackupOwnershipStore.OwnershipScan(List.of(), List.of());
                ownershipReadable = false;
            }
            for (BackupOwnershipStore.OwnershipIssue issue : ownershipScan.issues()) {
                diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                        issue.storageFailure() != null ? RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE
                        : issue.message().contains("Invalid owner collection") || issue.message().contains("canonical lowercase")
                                ? RemoteBackupInventoryResult.Diagnostic.Code.INVALID_OWNER_COLLECTION
                                : issue.message().contains("Unsupported ownership schema version")
                                ? RemoteBackupInventoryResult.Diagnostic.Code.UNSUPPORTED_METADATA_VERSION
                                : RemoteBackupInventoryResult.Diagnostic.Code.INVALID_METADATA,
                        Optional.of(issue.path()), issue.message(), Optional.ofNullable(issue.storageFailure())));
            }

            boolean claimsComplete = ownershipReadable && ownershipScan.issues().isEmpty();
            boolean identityComplete = true;
            Map<String, FileMetadata> childrenByName = new HashMap<>();
            Map<String, List<FileMetadata>> zipChildrenByIdentity = new HashMap<>();
            Map<String, List<FileMetadata>> filesByIdentity = new HashMap<>();
            Map<String, FileMetadata> filesByName = new HashMap<>();
            Set<String> unsafeIdentities = new HashSet<>();
            for (FileMetadata listed : listing) {
                if (!directChild(archiveDirectory, listed.path())) continue;
                String name = fileName(listed.path());
                childrenByName.put(name, listed);
                String portableName = identity(name);
                if (portableName.endsWith(".zip"))
                    zipChildrenByIdentity.computeIfAbsent(identity(name), ignored -> new ArrayList<>()).add(listed);
                if (listed.directory()) continue;
                if (portableName.endsWith(".part") || !portableName.endsWith(".zip")) continue;
                try { ManagedBackup.validateArchivePath(RemotePath.of(name)); }
                catch (IllegalArgumentException unsafe) {
                    identityComplete = false;
                    unsafeIdentities.add(identity(name));
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.UNSAFE_ARCHIVE_NAME, Optional.of(listed.path()),
                            "Unsafe archive filename was excluded: " + unsafe.getMessage(), Optional.empty()));
                    continue;
                }
                filesByName.put(name, listed);
                filesByIdentity.computeIfAbsent(identity(name), ignored -> new ArrayList<>()).add(listed);
            }

            Map<String, List<ManagedBackup>> claimsByIdentity = new HashMap<>();
            Map<String, ManagedBackup> claimsByName = new HashMap<>();
            for (ManagedBackup claim : ownershipScan.claims()) {
                String name = claim.archive().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.INVALID_METADATA, Optional.of(claim.archive()),
                            "Ownership record references a non-ZIP archive", Optional.empty()));
                    claimsComplete = false;
                    continue;
                }
                claimsByName.put(name, claim);
                claimsByIdentity.computeIfAbsent(identity(name), ignored -> new ArrayList<>()).add(claim);
            }

            Set<String> ambiguous = new HashSet<>();
            Set<String> identities = new HashSet<>();
            identities.addAll(zipChildrenByIdentity.keySet());
            identities.addAll(claimsByIdentity.keySet());
            identities.addAll(unsafeIdentities);
            for (String id : identities) {
                List<FileMetadata> files = filesByIdentity.getOrDefault(id, List.of());
                List<FileMetadata> zipChildren = zipChildrenByIdentity.getOrDefault(id, List.of());
                List<ManagedBackup> claims = claimsByIdentity.getOrDefault(id, List.of());
                boolean alias = unsafeIdentities.contains(id) || zipChildren.size() > 1 || claims.size() > 1
                        || (!files.isEmpty() && !claims.isEmpty()
                        && files.stream().anyMatch(file -> claims.stream().noneMatch(claim -> fileName(file.path()).equals(claim.archive().toString()))));
                if (alias) {
                    ambiguous.add(id);
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            claims.size() > 1 ? RemoteBackupInventoryResult.Diagnostic.Code.CONFLICTING_OWNERSHIP
                                    : RemoteBackupInventoryResult.Diagnostic.Code.AMBIGUOUS_ARCHIVE_IDENTITY,
                            files.isEmpty() ? claims.stream().findFirst().map(ManagedBackup::archive) : Optional.of(files.get(0).path()),
                            "Case-insensitive or portable-filesystem archive identity is ambiguous", Optional.empty()));
                }
            }

            boolean ownershipComplete = claimsComplete && identityComplete;
            boolean complete = ownershipComplete;

            List<RemoteBackupEntry> resultEntries = new ArrayList<>();
            Set<String> presentNames = filesByName.keySet();
            Set<String> absentDuringMetadata = new HashSet<>();
            for (FileMetadata listed : filesByName.values()) {
                String name = fileName(listed.path());
                String id = identity(name);
                Optional<ManagedBackup> claim = !ownershipComplete || ambiguous.contains(id)
                        ? Optional.empty() : Optional.ofNullable(claimsByName.get(name));
                Optional<FileMetadata> currentMetadata;
                boolean metadataFailed = false;
                try { currentMetadata = storage.metadata(listed.path()); }
                catch (IOException failure) {
                    diagnostics.add(storageDiagnostic(listed.path(), failure));
                    complete = false;
                    currentMetadata = Optional.of(listed);
                    metadataFailed = true;
                }
                if (currentMetadata.isEmpty()) {
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE, Optional.of(listed.path()),
                            "Archive disappeared during inventory scan", Optional.empty()));
                    complete = false;
                    absentDuringMetadata.add(name);
                    continue;
                }
                RemoteBackupEntry.Status status;
                if (ambiguous.contains(id)) status = RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY;
                else if (!ownershipComplete) status = RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN;
                else if (metadataFailed || currentMetadata.get().directory()) status = RemoteBackupEntry.Status.ARCHIVE_METADATA_UNAVAILABLE;
                else if (claim.isEmpty()) status = RemoteBackupEntry.Status.UNMANAGED;
                else if (currentMetadata.get().size() < 0) status = RemoteBackupEntry.Status.MANAGED_SIZE_UNKNOWN;
                else if (currentMetadata.get().size() == claim.get().size()) status = RemoteBackupEntry.Status.MANAGED_SIZE_MATCH;
                else status = RemoteBackupEntry.Status.MANAGED_SIZE_MISMATCH;
                if (!metadataFailed && currentMetadata.get().directory()) {
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.INAPPROPRIATE_TARGET, Optional.of(listed.path()),
                            "Archive path resolves to a directory", Optional.empty()));
                }
                if (status == RemoteBackupEntry.Status.MANAGED_SIZE_MISMATCH) {
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.ARCHIVE_SIZE_MISMATCH, Optional.of(listed.path()),
                            "Remote archive size does not match its ownership record", Optional.empty()));
                }
                resultEntries.add(new RemoteBackupEntry(listed.path(), currentMetadata,
                        status == RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN || status == RemoteBackupEntry.Status.ARCHIVE_METADATA_UNAVAILABLE ? Optional.empty() : claim,
                        status, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
            }

            for (ManagedBackup claim : ownershipScan.claims()) {
                String name = claim.archive().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) continue;
                String id = identity(name);
                if (presentNames.contains(name) && !absentDuringMetadata.contains(name)) continue;
                FileMetadata inappropriate = childrenByName.get(name);
                if (inappropriate != null && !absentDuringMetadata.contains(name) && inappropriate.directory()) {
                    resultEntries.add(new RemoteBackupEntry(inappropriate.path(), Optional.of(inappropriate),
                            ownershipComplete && !ambiguous.contains(id) ? Optional.of(claim) : Optional.empty(),
                            RemoteBackupEntry.Status.INAPPROPRIATE_TARGET,
                            RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
                    diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                            RemoteBackupInventoryResult.Diagnostic.Code.INAPPROPRIATE_TARGET, Optional.of(inappropriate.path()),
                            "Ownership record path resolves to a directory or inappropriate target", Optional.empty()));
                    continue;
                }
                boolean aliasPresent = zipChildrenByIdentity.getOrDefault(id, List.of()).stream()
                        .anyMatch(child -> !absentDuringMetadata.contains(fileName(child.path())));
                if (aliasPresent) continue;
                RemoteBackupEntry.Status status = ambiguous.contains(id) ? RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY
                        : !ownershipComplete ? RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN : RemoteBackupEntry.Status.MISSING_ARCHIVE;
                Optional<ManagedBackup> visibleClaim = status == RemoteBackupEntry.Status.AMBIGUOUS_IDENTITY
                        || status == RemoteBackupEntry.Status.OWNERSHIP_UNKNOWN
                        ? Optional.empty() : Optional.of(claim);
                resultEntries.add(new RemoteBackupEntry(archiveDirectory.resolve(name), Optional.empty(), visibleClaim,
                        status, RemoteBackupEntry.IntegrityStatus.NOT_VERIFIED));
                diagnostics.add(new RemoteBackupInventoryResult.Diagnostic(
                        RemoteBackupInventoryResult.Diagnostic.Code.MISSING_ARCHIVE, Optional.of(archiveDirectory.resolve(name)),
                        "Ownership record references an archive that is not present", Optional.empty()));
            }

            resultEntries.sort(ordering());
            return new RemoteBackupInventoryResult(resultEntries, diagnostics, complete);
        }
    }

    private static Comparator<RemoteBackupEntry> ordering() {
        return Comparator.<RemoteBackupEntry, Boolean>comparing(entry -> entry.ownership().isEmpty())
                .thenComparing(entry -> entry.ownership().map(ManagedBackup::completedAt).orElse(null),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(entry -> entry.filesystemModifiedAt().orElse(null),
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(entry -> fileName(entry.path()), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(entry -> fileName(entry.path()));
    }

    private static RemoteBackupInventoryResult.Diagnostic storageDiagnostic(RemotePath path, IOException failure) {
        Optional<StorageException.Kind> kind = failure instanceof StorageException storageFailure
                ? Optional.of(storageFailure.kind()) : Optional.empty();
        return new RemoteBackupInventoryResult.Diagnostic(RemoteBackupInventoryResult.Diagnostic.Code.STORAGE_FAILURE,
                Optional.of(path), "Remote inventory read failed: " + failure.getMessage(), kind);
    }

    private static boolean directChild(RemotePath directory, RemotePath path) {
        return path.segments().size() == directory.segments().size() + 1
                && path.parent().filter(directory::equals).isPresent();
    }

    private static String fileName(RemotePath path) { return path.segments().get(path.segments().size() - 1); }
    private static String identity(String filename) { return filename.toLowerCase(Locale.ROOT).replaceAll("[ .]+$", ""); }
}
