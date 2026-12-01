package io.github.nyzeep.orchestella.runtime.distro;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class OfficialAlmaLinuxCatalogTest {
    public static void main(String[] arguments) throws IOException {
        DistroManifest almalinux = OfficialAlmaLinuxCatalog.almalinuxUmlFull();
        assertEquals("almalinux", almalinux.id());
        assertEquals("9.9", almalinux.version());
        assertEquals("aarch64", almalinux.architecture());
        assertEquals(
                URI.create("https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz"),
                almalinux.source());
        assertEquals(
                "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz",
                almalinux.rootfsFileName());
        assertEquals(
                "ac25b1e954253abf6a1c8214c7ad96c6c99046c50f179dd53888e63ed5a8d951",
                almalinux.sha256());
        assertEquals(68_561_576L, almalinux.sizeBytes());
        if (almalinux.signedSnapshot() != null) {
            throw new AssertionError("AlmaLinux pins a converted OCI layer, not a signed upstream archive");
        }

        // The conversion recipe is the audit record: the pinned identity must never drift from it.
        Path lock = Path.of("..", "..", "tools", "distro", "almalinux-9.9-uml-arm64-rootfs.lock.json");
        if (!Files.isRegularFile(lock)) {
            throw new AssertionError("missing AlmaLinux conversion lock: " + lock.toAbsolutePath());
        }
        String recorded = Files.readString(lock, StandardCharsets.UTF_8);
        assertContains(recorded, "\"sha256\": \"" + almalinux.sha256() + "\"");
        assertContains(recorded, "\"size_bytes\": " + almalinux.sizeBytes());
        assertContains(recorded, "\"file_name\": \"" + almalinux.rootfsFileName() + "\"");
    }

    private static void assertContains(String haystack, String needle) {
        if (!haystack.contains(needle)) {
            throw new AssertionError("conversion lock is missing: " + needle);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("pinned AlmaLinux identity changed: expected=" + expected + ", actual=" + actual);
        }
    }
}
