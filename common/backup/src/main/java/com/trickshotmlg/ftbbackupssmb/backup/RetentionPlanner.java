package com.trickshotmlg.ftbbackupssmb.backup;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Deterministic, side-effect-free retention policy evaluation. */
public final class RetentionPlanner {
    private RetentionPlanner() { }

    public static List<ManagedBackup> plan(Collection<ManagedBackup> backups, RetentionPolicy policy,
                                           String currentArchive, Instant now) {
        Objects.requireNonNull(backups); Objects.requireNonNull(policy); Objects.requireNonNull(now);
        List<ManagedBackup> ordered = backups.stream().filter(b -> b.ownerId().equalsIgnoreCase(policy.ownerId()))
                .sorted(Comparator.comparing(ManagedBackup::completedAt).thenComparing(b -> b.archive().toString())).toList();
        if (ordered.isEmpty()) return List.of();
        ManagedBackup newest = ordered.get(ordered.size() - 1);
        Set<ManagedBackup> selected = new LinkedHashSet<>();
        for (ManagedBackup backup : ordered) {
            if (!backup.equals(newest) && !backup.archive().toString().equals(currentArchive)
                    && policy.maxAgeDays() > 0 && Duration.between(backup.completedAt(), now).compareTo(Duration.ofDays(policy.maxAgeDays())) > 0) selected.add(backup);
        }
        List<ManagedBackup> remaining = new ArrayList<>(ordered); remaining.removeAll(selected);
        for (Iterator<ManagedBackup> iterator = remaining.iterator(); iterator.hasNext();) {
            ManagedBackup b = iterator.next();
            if (remaining.size() <= policy.maxBackups() || policy.maxBackups() == 0) break;
            if (b.equals(newest) || b.archive().toString().equals(currentArchive)) continue;
            selected.add(b); iterator.remove();
        }
        long limit = policy.maxTotalBytes();
        if (limit > 0) {
            long total = 0;
            for (ManagedBackup b : ordered) if (!selected.contains(b)) total = total > Long.MAX_VALUE - b.size() ? Long.MAX_VALUE : total + b.size();
            for (ManagedBackup b : ordered) {
                if (total <= limit) break;
                if (selected.contains(b) || b.equals(newest) || b.archive().toString().equals(currentArchive)) continue;
                selected.add(b); total = Math.max(0, total - b.size());
            }
        }
        return List.copyOf(selected);
    }
}
