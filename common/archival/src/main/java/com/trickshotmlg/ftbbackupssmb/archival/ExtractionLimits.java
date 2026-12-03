package com.trickshotmlg.ftbbackupssmb.archival;

/** Limits applied to actual extracted data, not merely ZIP header claims. */
public record ExtractionLimits(long maxEntries,long maxEntryBytes,long maxTotalBytes) {
    public ExtractionLimits { if(maxEntries<1||maxEntryBytes<1||maxTotalBytes<1)throw new IllegalArgumentException("Extraction limits must be positive"); }
    public static ExtractionLimits defaults(){return new ExtractionLimits(1_000_000,100L*1024*1024*1024,500L*1024*1024*1024);}
}
