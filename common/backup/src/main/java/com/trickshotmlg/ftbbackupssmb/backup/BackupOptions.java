package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import java.util.Objects;

/** Immutable archive creation and remote verification options. */
public record BackupOptions(int compressionLevel, VerificationPolicy verification, ExtractionLimits validationLimits) {
    public BackupOptions {
        if(compressionLevel < -1 || compressionLevel > 9) throw new IllegalArgumentException("compressionLevel must be -1 or between 0 and 9");
        Objects.requireNonNull(verification); Objects.requireNonNull(validationLimits);
    }
    /** Uses compression level 6 and remote SHA-256 verification. */
    public static BackupOptions defaults(){return new BackupOptions(6,VerificationPolicy.SHA256,ExtractionLimits.defaults());}
}
