package io.github.nyzeep.orchestella.runtime.distro;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class OfficialRockyLinuxCatalogTest {
    public static void main(String[] arguments) throws IOException {
        DistroManifest rocky = OfficialRockyLinuxCatalog.rockyUmlFull();
        assertEquals("rocky", rocky.id());
        assertEquals("9.9", rocky.version());
        assertEquals("aarch64", rocky.architecture());
        assertEquals(
                URI.create("https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/Rocky-9.9-20261112.0.aarch64-uml-systemd-rootfs.tar.gz"),
                rocky.source());
        assertEquals(
                "Rocky-9.9-20261112.0.aarch64-uml-systemd-rootfs.tar.gz",
                rocky.rootfsFileName());
        assertEquals(
                "207290726fb9e73a4c99c3d7cb6800f3274ead7c35389348bdff86420f037411",
                rocky.sha256());
        assertEquals(75_305_955L, rocky.sizeBytes());

        Path lock = Path.of("..", "..", "tools", "distro", "rocky-9.9-uml-arm64-rootfs.lock.json");
        if (!Files.isRegularFile(lock)) {
            throw new AssertionError("missing Rocky Linux conversion lock: " + lock.toAbsolutePath());
        }
        String recorded = Files.readString(lock, StandardCharsets.UTF_8);
        assertContains(recorded, "\"sha256\": \"" + rocky.sha256() + "\"");
        assertContains(recorded, "\"size_bytes\": " + rocky.sizeBytes());
        assertContains(recorded, "\"file_name\": \"" + rocky.rootfsFileName() + "\"");
        assertContains(recorded, "\"expectation\": \"systemd\"");
        assertContains(recorded, "\"systemd_included\": true");

        DistroManifest legacy = OfficialRockyLinuxCatalog.rocky();
        assertEquals("9.6", legacy.version());
        assertEquals("Rocky-9-Container-Base-9.6-20250531.0.aarch64.tar.xz", legacy.rootfsFileName());
        assertEquals(
                "257534a55c3422b91cf1bf2dfcd02a752d3b2661902b76350b7a9ca39cc27edb",
                legacy.sha256());
        assertEquals(50_342_584L, legacy.sizeBytes());
    }

    private static void assertContains(String haystack, String needle) {
        if (!haystack.contains(needle)) {
            throw new AssertionError("conversion lock is missing: " + needle);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("pinned Rocky Linux identity changed: expected=" + expected + ", actual=" + actual);
        }
    }
}
