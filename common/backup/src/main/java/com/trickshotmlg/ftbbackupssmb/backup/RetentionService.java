package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.storage.*;
import java.io.IOException;
import java.time.*;
import java.util.*;

/** Executes verified pruning for one exclusive owner/directory scope. Storage is borrowed. */
public final class RetentionService {
    private final Storage storage;
    public RetentionService(Storage storage) { this.storage = Objects.requireNonNull(storage); }

    /** Retention is safe only when this process exclusively owns the configured scope; SMB path operations are not atomic identity locks. */
    public RetentionResult execute(RemotePath archiveDirectory, RetentionPolicy policy, ManagedBackup current, Instant now) throws IOException {
        Objects.requireNonNull(archiveDirectory); Objects.requireNonNull(policy); Objects.requireNonNull(current); Objects.requireNonNull(now);
        synchronized (BackupNamespaceLock.lockFor(archiveDirectory)) {
            BackupOwnershipStore store = new BackupOwnershipStore(storage, archiveDirectory, policy.ownerId());
            ManagedBackup registered = store.read(current.archive()).orElseThrow(() -> new IOException("Current backup has no ownership record; retention was not run"));
            if (!registered.equals(current)) throw new IOException("Current backup ownership record does not match the published backup");
            List<ManagedBackup> inventory = new ArrayList<>(store.list());
            if (!inventory.contains(current)) throw new IOException("Current backup is absent from the ownership inventory");
            List<ManagedBackup> allClaims = store.allOwnerClaims();
            String currentIdentity = identity(current.archive().toString());
            if (allClaims.stream().filter(claim -> identity(claim.archive().toString()).equals(currentIdentity)).count() != 1)
                throw new IOException("Current backup has conflicting ownership claims");

            RemotePath currentPath = archiveDirectory.resolve(current.archive().toString());
            try {
                FileMetadata currentMetadata = storage.metadata(currentPath).orElseThrow(
                        () -> new CurrentBackupIntegrityException("Current backup is missing; retention was not run"));
                if (currentMetadata.directory() || currentMetadata.size() != current.size()
                        || !new BackupService(storage).sha256(currentPath).equals(current.sha256()))
                    throw new CurrentBackupIntegrityException("Current backup integrity check failed; retention was not run");
            } catch (CurrentBackupIntegrityException failure) {
                throw failure;
            } catch (IOException failure) {
                throw new CurrentBackupIntegrityException("Current backup could not be verified; retention was not run", failure);
            }

            List<ManagedBackup> missing = new ArrayList<>();
            List<ManagedBackup> present = new ArrayList<>();
            for (ManagedBackup backup : inventory) {
                if (!backup.equals(current) && allClaims.stream().filter(claim -> identity(claim.archive().toString()).equals(identity(backup.archive().toString()))).count() != 1)
                    throw new IOException("Managed archive has conflicting ownership claims; retention stopped");
                Optional<FileMetadata> metadata = storage.metadata(archiveDirectory.resolve(backup.archive().toString()));
                if (metadata.isEmpty()) { missing.add(backup); continue; }
                if (metadata.get().directory() || metadata.get().size() != backup.size()) throw new IOException("Managed archive identity or size mismatch; retention stopped");
                present.add(backup);
            }
            for (ManagedBackup stale : missing) store.remove(stale.archive());
            List<ManagedBackup> candidates = RetentionPlanner.plan(present, policy, current.archive().toString(), now);
            List<ManagedBackup> deleted = new ArrayList<>(); List<String> cleanupFailures = new ArrayList<>(); long reclaimed = 0;
            for (ManagedBackup candidate : candidates) {
                try {
                Optional<FileMetadata> before = storage.metadata(archiveDirectory.resolve(candidate.archive().toString()));
                if (before.isEmpty() || before.get().directory() || before.get().size() != candidate.size()) throw new IOException("Managed archive changed before deletion; retention stopped");
                String actualHash = new BackupService(storage).sha256(archiveDirectory.resolve(candidate.archive().toString()));
                if (!actualHash.equals(candidate.sha256())) throw new IOException("Managed archive SHA-256 mismatch; retention stopped");
                storage.delete(archiveDirectory.resolve(candidate.archive().toString()));
                deleted.add(candidate); reclaimed = reclaimed > Long.MAX_VALUE - candidate.size() ? Long.MAX_VALUE : reclaimed + candidate.size();
                try { store.remove(candidate.archive()); } catch (IOException cleanup) { cleanupFailures.add(candidate.archive() + ": " + cleanup.getClass().getSimpleName()); }
                } catch (IOException failure) {
                    RetentionResult partial = new RetentionResult(deleted, reclaimed, cleanupFailures, missing, present.stream()
                            .filter(b -> b.equals(current) || b.completedAt().equals(present.stream().map(ManagedBackup::completedAt).max(Comparator.naturalOrder()).orElse(b.completedAt()))).toList(), false);
                    throw new RetentionExecutionException("Retention stopped after a partial pass", failure, partial);
                }
            }
            List<ManagedBackup> protectedBackups = present.stream().filter(b -> !deleted.contains(b) && (b.equals(current)
                    || present.stream().filter(x -> !missing.contains(x)).max(Comparator.comparing(ManagedBackup::completedAt).thenComparing(x -> x.archive().toString())).orElse(b).equals(b))).toList();
            boolean satisfied = (policy.maxBackups() == 0 || present.size() - deleted.size() <= policy.maxBackups())
                    && (policy.maxTotalBytes() == 0 || total(present, deleted) <= policy.maxTotalBytes())
                    && (policy.maxAgeDays() == 0 || present.stream().filter(b -> !deleted.contains(b)).allMatch(b -> b.equals(current)
                    || Duration.between(b.completedAt(), now).compareTo(Duration.ofDays(policy.maxAgeDays())) <= 0));
            return new RetentionResult(deleted, reclaimed, cleanupFailures, missing, protectedBackups, satisfied);
        }
    }
    private static long total(List<ManagedBackup> backups, List<ManagedBackup> deleted) {
        long total = 0; for (ManagedBackup b : backups) if (!deleted.contains(b)) total = total > Long.MAX_VALUE - b.size() ? Long.MAX_VALUE : total + b.size(); return total;
    }
    private static String identity(String filename) { return filename.toLowerCase(Locale.ROOT).replaceAll("[ .]+$", ""); }
}
