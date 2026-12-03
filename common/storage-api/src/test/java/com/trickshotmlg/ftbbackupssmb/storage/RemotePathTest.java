package com.trickshotmlg.ftbbackupssmb.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class RemotePathTest {
    @Test void parsesEmptyRootAndNestedUnicode() {
        assertTrue(RemotePath.of("").isRoot());
        assertEquals("backups/世界/archive.zip", RemotePath.of("backups\\世界\\archive.zip").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside", "a/../b", "/absolute", "\\rooted", "C:/drive", "a//b", "a/./b", "a:b"})
    void rejectsAmbiguousOrEscapingPaths(String path) { assertThrows(IllegalArgumentException.class, () -> RemotePath.of(path)); }

    @Test void rejectsNull() { assertThrows(NullPointerException.class, () -> RemotePath.of(null)); }
    @Test void providesParentAndContainedResolution() {
        RemotePath root=RemotePath.of("");
        assertTrue(root.parent().isEmpty());
        RemotePath nested=RemotePath.of("a/b");
        assertEquals(RemotePath.of("a"),nested.parent().orElseThrow());
        assertEquals(RemotePath.of("a/b/c"),nested.resolve("c"));
        assertThrows(IllegalArgumentException.class,()->nested.resolve("../escape"));
        assertThrows(IllegalArgumentException.class,()->nested.resolve("/absolute"));
    }
}
