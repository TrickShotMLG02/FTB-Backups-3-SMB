package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveResult;

/** Result for a fully validated and extracted remote archive. */
public record RestoreResult(ArchiveResult archive, long downloadedBytes, String sha256) { }
