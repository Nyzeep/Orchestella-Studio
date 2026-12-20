package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class UmlGpuEndpointLayoutTest {
    private static final String VALID_TOKEN = "01234567".repeat(4) + "89abcdef".repeat(4);

    @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void exposesCanonicalLayoutConstants() {
        assertEquals("gpu-", UmlGpuEndpointLayout.GPU_ENDPOINT_DIR_PREFIX);
        assertEquals("gpu.token", UmlGpuEndpointLayout.TOKEN_FILE_NAME);
        assertEquals("gpu.ready", UmlGpuEndpointLayout.READY_FILE_NAME);
        assertEquals("hostfs", UmlGpuEndpointLayout.HOSTFS_SUBDIR_NAME);
        assertEquals("gpu.probe.json", UmlGpuEndpointLayout.PROBE_OUT_FILE_NAME);
        assertEquals(64, UmlGpuEndpointLayout.AUTH_TOKEN_HEX_LENGTH);
    }

    @Test
    public void preparesPrivateLayoutWritesTokenAndCleansUpIdempotently() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime").toPath();

        UmlGpuEndpointLayout.EndpointPaths paths =
                UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "gen-42", VALID_TOKEN);

        assertEquals(runtimeDir.resolve("gpu-inst-1-gen-42"), paths.endpointDir());
        assertEquals(paths.endpointDir().resolve("gpu.token"), paths.tokenFile());
        assertEquals(paths.endpointDir().resolve("gpu.ready"), paths.readyFile());
        assertEquals(paths.endpointDir().resolve("hostfs"), paths.hostfsDir());
        assertEquals(paths.endpointDir().resolve("gpu.probe.json"), paths.probeOutFile());

        assertTrue(Files.isDirectory(paths.endpointDir()));
        assertTrue(Files.isDirectory(paths.hostfsDir()));
        assertTrue(Files.isRegularFile(paths.tokenFile()));
        assertEquals(VALID_TOKEN, Files.readString(paths.tokenFile(), StandardCharsets.UTF_8));
        assertTrue(UmlGpuEndpointLayout.hasOwnerOnlyPermissions(paths.endpointDir()));
        assertTrue(UmlGpuEndpointLayout.hasOwnerOnlyPermissions(paths.hostfsDir()));
        assertTrue(UmlGpuEndpointLayout.hasOwnerOnlyPermissions(paths.tokenFile()));

        // Seed nested hostfs and ready files to ensure recursive cleanup removes everything.
        Path bulkDir = paths.hostfsDir().resolve("nested");
        Files.createDirectories(bulkDir);
        Files.writeString(bulkDir.resolve("frame.bin"), "payload", StandardCharsets.UTF_8);
        Files.writeString(paths.readyFile(), "READY 65356 1234\n", StandardCharsets.UTF_8);

        assertTrue(UmlGpuEndpointLayout.cleanup(paths));
        assertFalse(Files.exists(paths.tokenFile()));
        assertFalse(Files.exists(paths.hostfsDir()));
        assertFalse(Files.exists(paths.endpointDir()));

        // Cleanup is idempotent on already-deleted directories and null paths.
        assertTrue(UmlGpuEndpointLayout.cleanup(paths));
        assertTrue(UmlGpuEndpointLayout.cleanup(null));
    }

    @Test
    public void rejectsBlankIdentifiersAndPathTraversalGenerations() throws IOException {
        Path runtimeDir = tempFolder.newFolder("runtime-reject").toPath();

        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, null, "gen-1", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "   ", "gen-1", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", null, VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "   ", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "../escape", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "a/b", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "a\\b", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "..", VALID_TOKEN));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.prepare(runtimeDir, "../inst", "gen-1", VALID_TOKEN));
    }

    @Test
    public void sanitizesBenignPunctuationInGenerationWhileStayingInsideRuntimeDir()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-sanitize").toPath();

        UmlGpuEndpointLayout.EndpointPaths paths =
                UmlGpuEndpointLayout.prepare(
                        runtimeDir, "inst-1", "2026-12-06T08:30:00Z", VALID_TOKEN);

        assertEquals("2026-12-06T08_30_00Z", paths.safeGeneration());
        assertEquals(
                runtimeDir.toAbsolutePath().normalize(),
                paths.endpointDir().toAbsolutePath().normalize().getParent());
        assertTrue(UmlGpuEndpointLayout.cleanup(paths));
    }

    @Test
    public void rejectsInvalidHexTokensFailClosedWithoutCreatingTokenFile() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-token").toPath();

        String tooShort = "a".repeat(63);
        String tooLong = "a".repeat(65);
        String nonHex = "g".repeat(64);
        String uppercase = "A".repeat(64);
        String withNewline = "a".repeat(63) + "\n";

        for (String bad : new String[] {null, "", tooShort, tooLong, nonHex, uppercase, withNewline}) {
            assertFalse(UmlGpuEndpointLayout.isValidHexToken(bad));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> UmlGpuEndpointLayout.prepare(runtimeDir, "inst-1", "gen-bad", bad));
        }
        assertFalse(Files.exists(runtimeDir.resolve("gpu-inst-1-gen-bad")));
    }

    @Test
    public void isolatesDistinctInstancesSharingRuntimeDirAndEqualGeneration() throws Exception {
        Path runtimeDir = tempFolder.newFolder("runtime-shared").toPath();

        UmlGpuEndpointLayout.EndpointPaths pathsA =
                UmlGpuEndpointLayout.prepare(runtimeDir, "inst-alpha", "gen-1", VALID_TOKEN);
        UmlGpuEndpointLayout.EndpointPaths pathsB =
                UmlGpuEndpointLayout.prepare(runtimeDir, "inst-beta", "gen-1", VALID_TOKEN);

        assertEquals(runtimeDir.resolve("gpu-inst-alpha-gen-1"), pathsA.endpointDir());
        assertEquals(runtimeDir.resolve("gpu-inst-beta-gen-1"), pathsB.endpointDir());
        assertFalse(pathsA.endpointDir().equals(pathsB.endpointDir()));
        assertTrue(
                pathsA.endpointDir()
                        .getFileName()
                        .toString()
                        .startsWith(UmlGpuEndpointLayout.GPU_ENDPOINT_DIR_PREFIX));
        assertTrue(
                pathsB.endpointDir()
                        .getFileName()
                        .toString()
                        .startsWith(UmlGpuEndpointLayout.GPU_ENDPOINT_DIR_PREFIX));

        // Cleaning instance A must leave instance B's endpoint and token intact.
        assertTrue(UmlGpuEndpointLayout.cleanup(pathsA));
        assertFalse(Files.exists(pathsA.endpointDir()));
        assertTrue(Files.isRegularFile(pathsB.tokenFile()));
        assertTrue(UmlGpuEndpointLayout.cleanup(pathsB));
    }

    @Test
    public void verifiesPosixOwnerOnlyPermissionRulesDirectly() {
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
        Set<PosixFilePermission> worldReadable =
                EnumSet.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OTHERS_READ);

        assertTrue(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(dir0700, true));
        assertTrue(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(file0600, false));
        assertFalse(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(file0600, true));
        assertFalse(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(dir0700, false));
        assertFalse(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(groupReadable, false));
        assertFalse(UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(worldReadable, false));
    }

    @Test
    public void compositeSocketEnforces107ByteLimitUsesCacheFallbackAndLegacy8ArgConstructor()
            throws Exception {
        Path runtimeDir = tempFolder.newFolder("rt").toPath();
        UmlGpuEndpointLayout.EndpointPaths shortPaths =
                UmlGpuEndpointLayout.resolve(runtimeDir, "inst-1", "gen-1");
        UmlGpuEndpointLayout.EndpointPaths legacyPaths =
                new UmlGpuEndpointLayout.EndpointPaths(
                        shortPaths.instanceId(),
                        shortPaths.launchGeneration(),
                        shortPaths.safeGeneration(),
                        shortPaths.endpointDir(),
                        shortPaths.tokenFile(),
                        shortPaths.readyFile(),
                        shortPaths.hostfsDir(),
                        shortPaths.probeOutFile());
        assertEquals(null, legacyPaths.compositeSocketFile());

        Path shortCache = Paths.get("/tmp/c");
        Path deepSyntheticRuntime =
                Paths.get("/tmp/rt-deep/seg-1234567890/another-very-long-segment-1234567890/"
                        + "pad-segment-1234567890");
        UmlGpuEndpointLayout.EndpointPaths fallback =
                UmlGpuEndpointLayout.resolve(
                        deepSyntheticRuntime,
                        shortCache,
                        "inst-very-long-name-1234567890",
                        "gen-99");
        assertTrue(fallback.compositeSocketFile() != null);
        assertTrue(UmlGpuEndpointLayout.isValidUnixSocketPath(fallback.compositeSocketFile()));
        assertTrue(fallback.compositeSocketFile().startsWith(shortCache));

        Path tempCache = tempFolder.newFolder("c").toPath();
        if (UmlGpuEndpointLayout.isValidUnixSocketPath(tempCache.resolve("ug-0123456789ab/c.sock"))) {
            Path deepRuntime =
                    runtimeDir.resolve("deep-segment-1234567890")
                            .resolve("another-very-long-segment-1234567890");
            Files.createDirectories(deepRuntime);
            UmlGpuEndpointLayout.EndpointPaths prepared =
                    UmlGpuEndpointLayout.prepare(
                            deepRuntime,
                            tempCache,
                            "inst-very-long-name-1234567890",
                            "gen-99",
                            VALID_TOKEN);
            assertTrue(UmlGpuEndpointLayout.hasOwnerOnlyPermissions(
                    prepared.compositeSocketFile().getParent()));
            assertTrue(UmlGpuEndpointLayout.cleanup(prepared));
            assertFalse(Files.exists(prepared.compositeSocketFile().getParent()));
        }

        Path overlongCache =
                deepSyntheticRuntime.resolve("still-far-too-long-for-sun-path-segment-alpha-beta-gamma");
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlGpuEndpointLayout.resolve(
                        deepSyntheticRuntime, overlongCache, "inst-1", "gen-1"));
    }
}
