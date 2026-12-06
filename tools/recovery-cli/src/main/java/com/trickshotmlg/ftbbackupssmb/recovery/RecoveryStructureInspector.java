package com.trickshotmlg.ftbbackupssmb.recovery;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.TreeMap;

/** Performs a bounded, non-authoritative structural scan of extracted recovery contents. */
public final class RecoveryStructureInspector {
    private static final long MAX_VISITED_ENTRIES = 250_000;
    private static final int MAX_REPORTED_PATHS = 32;

    private RecoveryStructureInspector() { }

    /** Finds regular {@code level.dat} files without following links; the result does not validate Minecraft worlds. */
    public static Inspection inspect(Path contents) {
        return inspect(contents, MAX_VISITED_ENTRIES);
    }

    static Inspection inspect(Path contents, long maximumVisitedEntries) {
        if (maximumVisitedEntries < 1) throw new IllegalArgumentException("Inspection entry bound must be positive");
        Scan scan = new Scan(contents.toAbsolutePath().normalize(), maximumVisitedEntries);
        try {
            Files.walkFileTree(scan.root, scan);
        } catch (IOException | SecurityException unavailable) {
            scan.complete = false;
        }
        List<String> candidates = List.copyOf(scan.candidates);
        List<String> additional = new ArrayList<>();
        long additionalCount = 0;
        for (Map.Entry<String, Boolean> entry : scan.rootEntries.entrySet()) {
            String rootEntry = entry.getKey();
            if (scan.rootCandidate || scan.candidateTopLevel.contains(rootEntry)) continue;
            additionalCount++;
            if (additional.size() < MAX_REPORTED_PATHS) additional.add(rootEntry + (entry.getValue() ? "/" : ""));
        }
        Outcome outcome = !scan.complete ? Outcome.INSPECTION_INCOMPLETE
                : scan.candidateCount == 0 ? Outcome.NO_CANDIDATE
                : scan.candidateCount == 1 ? Outcome.SINGLE_CANDIDATE : Outcome.MULTIPLE_CANDIDATES;
        return new Inspection(outcome, candidates, scan.candidateCount,
                scan.candidateCount > candidates.size(), additional, additionalCount,
                additionalCount > additional.size(), scan.complete, scan.visited);
    }

    /** Structural scan outcome; candidate count never implies world identity or loadability. */
    public enum Outcome { SINGLE_CANDIDATE, MULTIPLE_CANDIDATES, NO_CANDIDATE, INSPECTION_INCOMPLETE }

    /** Immutable, bounded paths relative to the supplied contents directory. */
    public record Inspection(Outcome outcome, List<String> candidatePaths, long candidateCount,
                      boolean candidatePathsTruncated, List<String> additionalTopLevelContents,
                      long additionalTopLevelCount, boolean additionalContentsTruncated,
                      boolean inspectionComplete, long inspectedEntries) {
        public Inspection {
            candidatePaths = List.copyOf(candidatePaths);
            additionalTopLevelContents = List.copyOf(additionalTopLevelContents);
        }
    }

    private static final class Scan extends SimpleFileVisitor<Path> {
        private final Path root;
        private final long maximumVisitedEntries;
        private final TreeSet<String> candidates = new TreeSet<>();
        private final TreeMap<String, Boolean> rootEntries = new TreeMap<>();
        private final Set<String> candidateTopLevel = new java.util.HashSet<>();
        private long candidateCount;
        private long visited;
        private boolean complete = true;
        private boolean rootCandidate;

        private Scan(Path root, long maximumVisitedEntries) {
            this.root = root;
            this.maximumVisitedEntries = maximumVisitedEntries;
        }

        @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
            if (directory.equals(root)) return FileVisitResult.CONTINUE;
            if (!visit()) return FileVisitResult.TERMINATE;
            Path relative = root.relativize(directory).normalize();
            if (relative.getNameCount() == 1) rootEntries.put(relative.toString(), true);
            if (attributes.isSymbolicLink()) return FileVisitResult.SKIP_SUBTREE;
            return FileVisitResult.CONTINUE;
        }

        @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
            if (!visit()) return FileVisitResult.TERMINATE;
            Path relative = root.relativize(file).normalize();
            if (relative.getNameCount() == 1) rootEntries.put(relative.toString(), attributes.isDirectory());
            if (attributes.isRegularFile() && file.getFileName().toString().equals("level.dat")) {
                Path parent = relative.getParent();
                String candidate = parent == null ? "." : portable(parent);
                candidateCount++;
                if (candidate.equals(".")) rootCandidate = true;
                else candidateTopLevel.add(parent.getName(0).toString());
                addBounded(candidates, candidate);
            }
            return FileVisitResult.CONTINUE;
        }

        @Override public FileVisitResult visitFileFailed(Path file, IOException failure) {
            if (!visit()) return FileVisitResult.TERMINATE;
            complete = false;
            return FileVisitResult.CONTINUE;
        }

        private boolean visit() {
            if (visited >= maximumVisitedEntries) {
                complete = false;
                return false;
            }
            visited++;
            return true;
        }

        private static void addBounded(TreeSet<String> paths, String value) {
            paths.add(value);
            if (paths.size() > MAX_REPORTED_PATHS) paths.pollLast();
        }
    }

    private static String portable(Path path) {
        StringBuilder result = new StringBuilder();
        for (Path component : path) {
            if (!result.isEmpty()) result.append('/');
            result.append(component);
        }
        return result.toString();
    }
}
