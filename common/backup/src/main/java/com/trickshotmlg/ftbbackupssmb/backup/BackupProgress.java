package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveProgress;

/** Synchronous progress notification. A callback exception aborts the operation. */
public record BackupProgress(Stage stage, ArchiveProgress archiveProgress, long bytesProcessed, long bytesTotal) {
    public enum Stage { ARCHIVING, UPLOADING, VERIFYING, FINALIZING, DOWNLOADING, VALIDATING, RESTORING }
}
