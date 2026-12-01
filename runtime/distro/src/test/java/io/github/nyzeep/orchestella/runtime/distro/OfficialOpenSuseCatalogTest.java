package io.github.nyzeep.orchestella.runtime.distro;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class OfficialOpenSuseCatalogTest {
    public static void main(String[] arguments) throws IOException {
        DistroManifest opensuseUml = OfficialOpenSuseCatalog.opensuseUmlFull();
        assertEquals("opensuse", opensuseUml.id());
        assertEquals("16.1", opensuseUml.version());
        assertEquals("aarch64", opensuseUml.architecture());
        assertEquals(
                URI.create("https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz"),
                opensuseUml.source());
        assertEquals(
                "openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz",
                opensuseUml.rootfsFileName());
        assertEquals(
                "dbe9dd5e4a6e1a6b5c901a2541c49246e95e7c5a132c413ef56f9275dcba099e",
                opensuseUml.sha256());
        assertEquals(49_786_864L, opensuseUml.sizeBytes());

        Path lock = Path.of("..", "..", "tools", "distro", "opensuse-leap-16.1-uml-arm64-rootfs.lock.json");
        if (!Files.isRegularFile(lock)) {
            throw new AssertionError("missing openSUSE Leap conversion lock: " + lock.toAbsolutePath());
        }
        String recorded = Files.readString(lock, StandardCharsets.UTF_8);
        assertContains(recorded, "\"schema_version\": 2");
        assertContains(recorded, "\"distro_id\": \"opensuse\"");
        assertContains(recorded, "\"version\": \"16.1\"");
        assertContains(recorded, "\"sha256\": \"" + opensuseUml.sha256() + "\"");
        assertContains(recorded, "\"size_bytes\": " + opensuseUml.sizeBytes());
        assertContains(recorded, "\"file_name\": \"" + opensuseUml.rootfsFileName() + "\"");
        assertContains(recorded, "\"expectation\": \"systemd\"");
        assertContains(recorded, "\"systemd_included\": true");
        assertContains(recorded, "\"id\": \"rpm-zypper\"");
        assertContains(recorded, "\"signer_fingerprint\": \"AD485664E901B867051AB15F35A2F86E29B700A4\"");

        DistroManifest legacy = OfficialOpenSuseCatalog.opensuse();
        assertEquals("opensuse", legacy.id());
        assertEquals("15.6", legacy.version());
        assertEquals("aarch64", legacy.architecture());
        assertEquals(
                "opensuse-leap-image.aarch64-15.6.0-lxc-Build19.146.tar.xz",
                legacy.rootfsFileName());
        assertEquals(
                "19d113ae23948bdd499e1e4ea140694a674a578c4812636b9452b6b33d47ecad",
                legacy.sha256());
        assertEquals(34_208_284L, legacy.sizeBytes());
    }

    private static void assertContains(String haystack, String needle) {
        if (!haystack.contains(needle)) {
            throw new AssertionError("conversion lock is missing: " + needle);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("pinned openSUSE identity changed: expected=" + expected + ", actual=" + actual);
        }
    }
}
