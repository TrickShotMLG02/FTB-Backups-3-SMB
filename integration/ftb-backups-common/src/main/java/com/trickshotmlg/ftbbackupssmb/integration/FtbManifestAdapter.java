package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.archival.ArchiveEntry;
import com.trickshotmlg.ftbbackupssmb.archival.ArchiveManifest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** Converts FTB's ordinary path-to-entry manifest without scanning the instance filesystem. */
public final class FtbManifestAdapter {
    private FtbManifestAdapter() { }

    public static ArchiveManifest adapt(Map<Path, String> manifest) {
        return adapt(manifest, null);
    }

    /**
     * Converts FTB's explicit file manifest and refuses to archive the addon's credential configuration.
     * Filesystem identity checks also catch existing symlinks and aliases that resolve to that file.
     */
    public static ArchiveManifest adapt(Map<Path, String> manifest, Path protectedConfigFile) {
        Objects.requireNonNull(manifest, "manifest");
        Path protectedFile = protectedConfigFile == null ? null : protectedConfigFile.toAbsolutePath().normalize();
        Path protectedDirectory = protectedFile == null ? null : protectedFile.getParent();
        for (Path source : manifest.keySet()) {
            Objects.requireNonNull(source, "manifest source");
            if (protectedFile != null) {
                try {
                    if (isProtected(source, protectedFile, protectedDirectory)) {
                        throw new IllegalArgumentException("The FTB manifest includes config/ftbbackupssmb.toml, which contains SMB credentials; remove it from extra_files");
                    }
                } catch (IOException e) {
                    throw new IllegalArgumentException("Cannot safely verify whether an FTB manifest entry aliases config/ftbbackupssmb.toml; remove the entry from extra_files", e);
                }
            }
        }
        return ArchiveManifest.of(manifest.entrySet().stream()
                .map(entry -> ArchiveEntry.file(entry.getKey(), entry.getValue().replace('\\', '/')))
                .toList());
    }

    private static boolean isProtected(Path source, Path protectedFile, Path protectedDirectory) throws IOException {
        Path absolute = source.toAbsolutePath().normalize();
        if (absolute.equals(protectedFile) || absolute.equals(protectedDirectory)) return true;
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.exists(protectedFile, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(source, protectedFile)) return true;
        return Files.exists(protectedDirectory, LinkOption.NOFOLLOW_LINKS)
                && Files.isSameFile(source, protectedDirectory);
    }
}
