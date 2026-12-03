package com.trickshotmlg.ftbbackupssmb.archival;

import java.nio.file.Path;
import java.util.Objects;

/** A selected source path and its path inside an archive. Sources are never followed when symbolic links. */
public record ArchiveEntry(Path source, String name, Type type) {
    public enum Type { FILE, DIRECTORY }
    public ArchiveEntry {
        Objects.requireNonNull(source,"source"); Objects.requireNonNull(name,"name"); Objects.requireNonNull(type,"type");
        if(name.isBlank()) throw new IllegalArgumentException("Archive entry name is empty");
        if(name.endsWith("/") || name.endsWith("\\")) throw new IllegalArgumentException("Entry names must not end with a separator");
        ArchivePaths.validate(name);
        source=source.toAbsolutePath().normalize();
    }
    public static ArchiveEntry file(Path source,String name){return new ArchiveEntry(source,name,Type.FILE);}
    public static ArchiveEntry directory(Path source,String name){return new ArchiveEntry(source,name,Type.DIRECTORY);}
}
