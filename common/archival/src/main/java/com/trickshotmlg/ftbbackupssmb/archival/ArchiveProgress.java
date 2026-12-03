package com.trickshotmlg.ftbbackupssmb.archival;

/** Cumulative progress; byte and entry totals describe the operation's known input. */
public record ArchiveProgress(String currentEntry,long entriesProcessed,long entriesTotal,long bytesProcessed,long bytesTotal) { }
