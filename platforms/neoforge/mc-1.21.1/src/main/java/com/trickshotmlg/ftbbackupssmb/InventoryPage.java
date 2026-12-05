package com.trickshotmlg.ftbbackupssmb;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;

import java.util.List;

/** Bounded, Minecraft-independent pagination and literal-safe formatting for remote inventory results. */
record InventoryPage(int page, int pageCount, List<String> lines, boolean complete, List<String> diagnostics) {
    static final int PAGE_SIZE = 10;

    InventoryPage {
        lines = List.copyOf(lines);
        diagnostics = List.copyOf(diagnostics);
    }

    static InventoryPage of(RemoteBackupInventoryResult inventory, int requestedPage) {
        if (requestedPage < 1) throw new IllegalArgumentException("page must be positive");
        int count = inventory.entries().isEmpty() ? 1 : 1 + (inventory.entries().size() - 1) / PAGE_SIZE;
        if (requestedPage > count) throw new IllegalArgumentException("page is outside the inventory");
        int from = Math.min(inventory.entries().size(), (requestedPage - 1) * PAGE_SIZE);
        int to = Math.min(inventory.entries().size(), from + PAGE_SIZE);
        List<String> lines = inventory.entries().subList(from, to).stream().map(InventoryPage::format).toList();
        List<String> diagnostics = inventory.diagnostics().stream().limit(3)
                .map(diagnostic -> sanitize(diagnostic.message())).toList();
        return new InventoryPage(requestedPage, count, lines, inventory.complete(), diagnostics);
    }

    private static String format(RemoteBackupEntry entry) {
        String filename = sanitize(entry.path().segments().getLast());
        String actualSize = entry.remoteMetadata().filter(metadata -> !metadata.directory() && metadata.size() >= 0)
                .map(metadata -> Long.toString(metadata.size()) + " B").orElse("size unknown");
        String owner = entry.ownership().map(backup -> backup.ownerId()).map(InventoryPage::sanitize).orElse("-");
        return filename + " | " + actualSize + " | owner " + owner + " | " + status(entry.status());
    }

    private static String status(RemoteBackupEntry.Status status) {
        return switch (status) {
            case MANAGED_SIZE_MATCH -> "managed; recorded size matches (not SHA-256 verified)";
            case MANAGED_SIZE_MISMATCH -> "size mismatch";
            case MANAGED_SIZE_UNKNOWN -> "managed; size unknown";
            case MISSING_ARCHIVE -> "missing archive";
            case UNMANAGED -> "unmanaged";
            case AMBIGUOUS_IDENTITY -> "ambiguous ownership";
            case OWNERSHIP_UNKNOWN -> "ownership unknown";
            case ARCHIVE_METADATA_UNAVAILABLE, INAPPROPRIATE_TARGET -> "archive metadata unavailable";
        };
    }

    private static String sanitize(String value) {
        return value.replaceAll("[\\p{Cntrl}]", "?");
    }
}
