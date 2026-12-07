package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class UmlShmDisplayLayoutTest {
    @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void exposesCanonicalDisplayLayoutConstants() {
        assertEquals("display-", UmlShmDisplayLayout.DISPLAY_ENDPOINT_DIR_PREFIX);
        assertEquals("hostfs", UmlShmDisplayLayout.HOSTFS_SUBDIR_NAME);
        assertEquals("display.shm", UmlShmDisplayLayout.SHM_FILE_NAME);
    }

    @Test
    public void preparesPrivateLayoutSizesRingFileAndCleansUpIdempotently() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-display").toPath();
        long ringSize = 4096L + 3L * 65_536L;

        UmlShmDisplayLayout.LayoutPaths paths =
                UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "gen-42", ringSize);

        assertEquals(runtimeDir.resolve("display-inst-1-gen-42"), paths.endpointDir());
        assertEquals(paths.endpointDir().resolve("hostfs"), paths.hostfsDir());
        assertEquals(paths.hostfsDir().resolve("display.shm"), paths.shmFile());

        assertTrue(Files.isDirectory(paths.endpointDir()));
        assertTrue(Files.isDirectory(paths.hostfsDir()));
        assertTrue(Files.isRegularFile(paths.shmFile()));
        assertEquals(ringSize, Files.size(paths.shmFile()));
        assertTrue(UmlShmDisplayLayout.hasOwnerOnlyPermissions(paths.endpointDir()));
        assertTrue(UmlShmDisplayLayout.hasOwnerOnlyPermissions(paths.hostfsDir()));
        assertTrue(UmlShmDisplayLayout.hasOwnerOnlyPermissions(paths.shmFile()));

        // Seed an extra file inside hostfs to verify recursive removal.
        Files.writeString(paths.hostfsDir().resolve("extra.tmp"), "junk", StandardCharsets.UTF_8);

        assertTrue(UmlShmDisplayLayout.cleanup(paths));
        assertFalse(Files.exists(paths.shmFile()));
        assertFalse(Files.exists(paths.hostfsDir()));
        assertFalse(Files.exists(paths.endpointDir()));

        // Idempotent on already deleted paths and null.
        assertTrue(UmlShmDisplayLayout.cleanup(paths));
        assertTrue(UmlShmDisplayLayout.cleanup(null));
    }

    @Test
    public void supportsDefaultFiftyMiBRingFileSize() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-50m").toPath();
        long fullSize = 4096L + 3L * 16_777_216L; // 50_335_744 bytes

        UmlShmDisplayLayout.LayoutPaths paths =
                UmlShmDisplayLayout.prepare(runtimeDir, "inst-full", "gen-1", fullSize);
        try {
            assertEquals(50_335_744L, Files.size(paths.shmFile()));
        } finally {
            assertTrue(UmlShmDisplayLayout.cleanup(paths));
        }
    }

    @Test
    public void rejectsInvalidIdentifiersTraversalAndRingSizesFailClosed() throws IOException {
        Path runtimeDir = tempFolder.newFolder("runtime-reject").toPath();
        long validSize = 8192L;

        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(null, "inst-1", "gen-1", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, null, "gen-1", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "   ", "gen-1", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", null, validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "../escape", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "a/b", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "a\\b", validSize));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "../inst", "gen-1", validSize));

        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "gen-bad", 0L));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "gen-bad", -4096L));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "gen-bad", 4095L));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmDisplayLayout.prepare(runtimeDir, "inst-1", "gen-bad", 1L << 32));
        assertFalse(Files.exists(runtimeDir.resolve("display-inst-1-gen-bad")));
    }

    @Test
    public void isolatesDistinctInstancesAndVerifiesPosixRules() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-shared").toPath();

        UmlShmDisplayLayout.LayoutPaths pathsA =
                UmlShmDisplayLayout.prepare(runtimeDir, "inst-alpha", "gen-1", 8192L);
        UmlShmDisplayLayout.LayoutPaths pathsB =
                UmlShmDisplayLayout.prepare(runtimeDir, "inst-beta", "gen-1", 8192L);

        assertEquals(runtimeDir.resolve("display-inst-alpha-gen-1"), pathsA.endpointDir());
        assertEquals(runtimeDir.resolve("display-inst-beta-gen-1"), pathsB.endpointDir());

        assertTrue(UmlShmDisplayLayout.cleanup(pathsA));
        assertFalse(Files.exists(pathsA.endpointDir()));
        assertTrue(Files.isRegularFile(pathsB.shmFile()));
        assertTrue(UmlShmDisplayLayout.cleanup(pathsB));

        Set<PosixFilePermission> dir0700 =
                EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE);
        Set<PosixFilePermission> file0600 =
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        Set<PosixFilePermission> groupReadable =
                EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ);
        assertTrue(UmlShmDisplayLayout.isOwnerOnlyPosixPermissions(dir0700, true));
        assertTrue(UmlShmDisplayLayout.isOwnerOnlyPosixPermissions(file0600, false));
        assertFalse(UmlShmDisplayLayout.isOwnerOnlyPosixPermissions(groupReadable, false));
    }
}
