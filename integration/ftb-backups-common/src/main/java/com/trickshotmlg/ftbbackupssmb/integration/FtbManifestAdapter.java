package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** Converts FTB's ordinary path-to-entry manifest without scanning the instance filesystem. */
public final class FtbManifestAdapter {
    private FtbManifestAdapter() { }

    public static ArchiveManifest adapt(Map<Path, String> manifest) {
        Objects.requireNonNull(manifest, "manifest");
        return ArchiveManifest.of(manifest.entrySet().stream()
                .map(entry -> ArchiveEntry.file(entry.getKey(), entry.getValue().replace('\\', '/')))
                .toList());
    }
}
