package com.trickshotmlg.ftbbackupssmb.archival;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class ArchivePaths {
    private ArchivePaths() { }
    static List<String> validate(String name) {
        if(name.isBlank() || name.startsWith("/") || name.startsWith("\\") || name.matches("^[A-Za-z]:.*")) throw new IllegalArgumentException("Unsafe archive path");
        String normalized=name.replace('\\','/');
        String[] parts=normalized.split("/",-1); List<String> result=new ArrayList<>();
        for(String part:parts) {
            if(part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf(':')>=0 || part.indexOf('\0')>=0) throw new IllegalArgumentException("Unsafe archive path");
            result.add(part);
        }
        return result;
    }
    static Path resolveContained(Path root,String name) {
        Path result=root;
        for(String part:validate(name)) result=result.resolve(part);
        result=result.normalize();
        if(!result.startsWith(root)) throw new IllegalArgumentException("Archive entry escapes destination");
        return result;
    }
}
