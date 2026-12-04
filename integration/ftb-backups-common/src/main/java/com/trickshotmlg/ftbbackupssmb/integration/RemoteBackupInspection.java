package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupEntry;
import com.trickshotmlg.ftbbackupssmb.backup.RemoteBackupInventoryResult;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Read-only result of looking up one exact filename in the configured remote archive directory. */
public record RemoteBackupInspection(Optional<RemoteBackupEntry> entry, boolean inventoryComplete,
                                     List<RemoteBackupInventoryResult.Diagnostic> diagnostics) {
    public RemoteBackupInspection {
        entry = Objects.requireNonNull(entry);
        diagnostics = List.copyOf(diagnostics);
    }
}
