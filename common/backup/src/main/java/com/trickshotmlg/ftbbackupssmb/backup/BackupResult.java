package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;
import com.trickshotmlg.ftbbackupssmb.storage.RemotePath;
import java.util.Objects;

/** Result returned only after remote publication succeeds. */
public record BackupResult(RemotePath archive, ArchiveResult archiveResult, VerificationPolicy verification, String sha256) {
    public BackupResult { Objects.requireNonNull(archive);Objects.requireNonNull(archiveResult);Objects.requireNonNull(verification); }
}
