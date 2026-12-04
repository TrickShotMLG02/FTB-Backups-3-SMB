package com.trickshotmlg.ftbbackupssmb.backup;

import java.util.List;

/** Actual outcomes of one retention pass; metadata cleanup failures do not undo archive deletion. */
public record RetentionResult(List<ManagedBackup> deleted, long reclaimedBytes, List<String> metadataCleanupFailures,
                              List<ManagedBackup> confirmedMissing, List<ManagedBackup> protectedBackups,
                              boolean limitsSatisfied) {
    public RetentionResult {
        deleted = List.copyOf(deleted); metadataCleanupFailures = List.copyOf(metadataCleanupFailures);
        confirmedMissing = List.copyOf(confirmedMissing); protectedBackups = List.copyOf(protectedBackups);
    }
}
