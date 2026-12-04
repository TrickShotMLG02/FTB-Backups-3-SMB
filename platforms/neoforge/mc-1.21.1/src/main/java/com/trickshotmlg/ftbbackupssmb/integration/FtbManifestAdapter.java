package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Objects;

/** Adapts the explicit file selection supplied by FTB Backups without scanning the instance again. */
final class FtbManifestAdapter {
    private FtbManifestAdapter() { }

    static ArchiveManifest adapt(Map<Path, String> manifest) {
        Objects.requireNonNull(manifest);
        ArrayList<ArchiveEntry> entries = new ArrayList<>(manifest.size());
        manifest.forEach((source, archiveName) -> entries.add(ArchiveEntry.file(
                Objects.requireNonNull(source, "FTB manifest source"),
                Objects.requireNonNull(archiveName, "FTB archive path").replace('\\', '/'))));
        return ArchiveManifest.of(entries);
    }
}
