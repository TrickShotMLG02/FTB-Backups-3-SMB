package com.trickshotmlg.ftbbackupssmb.archival;

/** Counts finalized successfully by an archive operation. */
public record ArchiveResult(long files,long directories,long uncompressedBytes,long archiveBytes) { }
