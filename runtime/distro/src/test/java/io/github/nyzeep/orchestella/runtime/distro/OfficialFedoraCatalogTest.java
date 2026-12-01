package io.github.nyzeep.orchestella.runtime.distro;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class OfficialFedoraCatalogTest {
    public static void main(String[] arguments) throws IOException {
        DistroManifest fedoraUml = OfficialFedoraCatalog.fedoraUmlFull();
        assertEquals("fedora", fedoraUml.id());
        assertEquals("45", fedoraUml.version());
        assertEquals("aarch64", fedoraUml.architecture());
        assertEquals(
                URI.create("https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/Fedora-45-1.4-aarch64-uml-rootfs.tar.gz"),
                fedoraUml.source());
        assertEquals(
                "Fedora-45-1.4-aarch64-uml-rootfs.tar.gz",
                fedoraUml.rootfsFileName());
        assertEquals(
                "21506706d0e7a524c6463e70367edb12f1c882e8c70541b4fe31668554d96989",
                fedoraUml.sha256());
        assertEquals(156_969_489L, fedoraUml.sizeBytes());

        Path lock = Path.of("..", "..", "tools", "distro", "fedora-45-uml-arm64-rootfs.lock.json");
        if (!Files.isRegularFile(lock)) {
            throw new AssertionError("missing Fedora Linux conversion lock: " + lock.toAbsolutePath());
        }
        String recorded = Files.readString(lock, StandardCharsets.UTF_8);
        assertContains(recorded, "\"schema_version\": 2");
        assertContains(recorded, "\"distro_id\": \"fedora\"");
        assertContains(recorded, "\"version\": \"45\"");
        assertContains(recorded, "\"sha256\": \"" + fedoraUml.sha256() + "\"");
        assertContains(recorded, "\"size_bytes\": " + fedoraUml.sizeBytes());
        assertContains(recorded, "\"file_name\": \"" + fedoraUml.rootfsFileName() + "\"");
        assertContains(recorded, "\"expectation\": \"systemd\"");
        assertContains(recorded, "\"systemd_included\": true");
        assertContains(recorded, "\"id\": \"rpm-dnf5\"");

        DistroManifest legacy = OfficialFedoraCatalog.fedora();
        assertEquals("43", legacy.version());
        assertEquals("fedora-43-minimal-rootfs.tar.gz", legacy.rootfsFileName());
        assertEquals(
                "59327d988a136a185148842cf6625366e4815cb7e85d3d0802453c7b9e4af497",
                legacy.sha256());
        assertEquals(51_525_008L, legacy.sizeBytes());
    }

    private static void assertContains(String haystack, String needle) {
        if (!haystack.contains(needle)) {
            throw new AssertionError("conversion lock is missing: " + needle);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("pinned Fedora Linux identity changed: expected=" + expected + ", actual=" + actual);
        }
    }
}
