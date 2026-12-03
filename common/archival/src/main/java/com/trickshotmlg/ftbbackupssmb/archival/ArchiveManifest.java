package com.trickshotmlg.ftbbackupssmb.archival;

import java.util.*;

/** Immutable explicit selection of files and directories to archive. */
public final class ArchiveManifest {
    private final List<ArchiveEntry> entries;
    private ArchiveManifest(List<ArchiveEntry> entries){this.entries=List.copyOf(entries);}
    public static ArchiveManifest of(Collection<ArchiveEntry> entries) {
        Objects.requireNonNull(entries); List<ArchiveEntry> copy=List.copyOf(entries);
        Map<String,ArchiveEntry.Type> names=new HashMap<>();
        for(ArchiveEntry e:copy){Objects.requireNonNull(e);String n=e.name().replace('\\','/'); if(names.putIfAbsent(n,e.type())!=null)throw new IllegalArgumentException("Duplicate archive entry: "+n);}
        for(String n:names.keySet()) { int slash=n.indexOf('/'); while(slash>=0){String parent=n.substring(0,slash); if(names.get(parent)==ArchiveEntry.Type.FILE)throw new IllegalArgumentException("File conflicts with child entry: "+parent); slash=n.indexOf('/',slash+1);} }
        return new ArchiveManifest(copy);
    }
    public static ArchiveManifest empty(){return new ArchiveManifest(List.of());}
    public List<ArchiveEntry> entries(){return entries;}
    public int fileCount(){return (int)entries.stream().filter(e->e.type()==ArchiveEntry.Type.FILE).count();}
}
