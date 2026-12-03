package com.trickshotmlg.ftbbackupssmb.backup;

import com.trickshotmlg.ftbbackupssmb.archival.ExtractionLimits;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Restoration policy. A null temporary directory uses the platform default. Expected size and digest,
 * when supplied, are checked against the downloaded remote bytes before ZIP validation and extraction.
 */
public record RestoreOptions(boolean overwrite, ExtractionLimits limits, Path temporaryDirectory, Long expectedArchiveSize, String expectedSha256) {
    public RestoreOptions {
        Objects.requireNonNull(limits);
        if(expectedArchiveSize!=null&&expectedArchiveSize<0)throw new IllegalArgumentException("expectedArchiveSize must be non-negative");
        if(expectedSha256!=null&&!expectedSha256.matches("(?i)[0-9a-f]{64}"))throw new IllegalArgumentException("expectedSha256 must be a SHA-256 hex digest");
        if(temporaryDirectory!=null)temporaryDirectory=temporaryDirectory.toAbsolutePath().normalize();
    }
    public static RestoreOptions defaults(){return new RestoreOptions(false,ExtractionLimits.defaults(),null,null,null);}
}
