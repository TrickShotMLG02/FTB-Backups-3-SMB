package com.trickshotmlg.ftbbackupssmb.recovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryStructureInspectorTest {
    @TempDir Path temp;

    @Test void recognizesConventionalCustomAndSingleplayerStyleWorldDirectoriesAndSortsCandidates() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        level(contents, "world");
        level(contents, "custom-world");
        level(contents, "saves/survival");
        Files.createDirectories(contents.resolve("config"));
        Files.writeString(contents.resolve("server.properties"), "server");

        var result = RecoveryStructureInspector.inspect(contents);

        assertEquals(RecoveryStructureInspector.Outcome.MULTIPLE_CANDIDATES, result.outcome());
        assertEquals(List.of("custom-world", "saves/survival", "world"), result.candidatePaths());
        assertEquals(3, result.candidateCount());
        assertEquals(List.of("config/", "server.properties"), result.additionalTopLevelContents());
        assertEquals(2, result.additionalTopLevelCount());
        assertTrue(result.inspectionComplete());
    }

    @Test void recognizesContentsRootAndNestedCandidatesWithoutSelectingOne() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        Files.writeString(contents.resolve("level.dat"), "root level");
        level(contents, "nested/world");

        var result = RecoveryStructureInspector.inspect(contents);

        assertEquals(RecoveryStructureInspector.Outcome.MULTIPLE_CANDIDATES, result.outcome());
        assertEquals(List.of(".", "nested/world"), result.candidatePaths());
        assertTrue(result.additionalTopLevelContents().isEmpty(), "a contents-root candidate overlaps the entire tree");
    }

    @Test void reportsNoCandidateAndSummarizesAdditionalTreeEntries() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        Files.createDirectories(contents.resolve("config/mods"));
        Files.writeString(contents.resolve("server.properties"), "server");

        var result = RecoveryStructureInspector.inspect(contents);

        assertEquals(RecoveryStructureInspector.Outcome.NO_CANDIDATE, result.outcome());
        assertTrue(result.candidatePaths().isEmpty());
        assertEquals(List.of("config/", "server.properties"), result.additionalTopLevelContents());
        assertEquals(2, result.additionalTopLevelCount());
    }

    @Test void boundsReportedPathsAndKeepsTheLexicographicallyFirstCandidates() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        for (int i = 39; i >= 0; i--) level(contents, "world-%02d".formatted(i));

        var result = RecoveryStructureInspector.inspect(contents);

        assertEquals(RecoveryStructureInspector.Outcome.MULTIPLE_CANDIDATES, result.outcome());
        assertEquals(40, result.candidateCount());
        assertEquals(32, result.candidatePaths().size());
        assertTrue(result.candidatePathsTruncated());
        assertEquals("world-00", result.candidatePaths().getFirst());
        assertEquals("world-31", result.candidatePaths().getLast());
    }

    @Test void marksInspectionIncompleteWhenTheFilesystemEntryBoundIsReached() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        level(contents, "world");
        Files.writeString(contents.resolve("outside.txt"), "extra");

        var result = RecoveryStructureInspector.inspect(contents, 1);

        assertEquals(RecoveryStructureInspector.Outcome.INSPECTION_INCOMPLETE, result.outcome());
        assertFalse(result.inspectionComplete());
        assertTrue(result.inspectedEntries() <= 1);
    }

    @Test void doesNotFollowSymbolicDirectoryLinksWhenSupported() throws Exception {
        Path contents = Files.createDirectory(temp.resolve("contents"));
        Path external = Files.createDirectory(temp.resolve("external"));
        level(temp, "external");
        try {
            Files.createSymbolicLink(contents.resolve("linked-world"), external);
        } catch (UnsupportedOperationException | java.io.IOException | SecurityException unavailable) {
            return;
        }

        var result = RecoveryStructureInspector.inspect(contents);

        assertEquals(RecoveryStructureInspector.Outcome.NO_CANDIDATE, result.outcome());
        assertFalse(result.candidatePaths().contains("linked-world"));
    }

    private static void level(Path root, String directory) throws Exception {
        Path world = Files.createDirectories(root.resolve(directory));
        Files.writeString(world.resolve("level.dat"), "structural fixture only");
    }
}
