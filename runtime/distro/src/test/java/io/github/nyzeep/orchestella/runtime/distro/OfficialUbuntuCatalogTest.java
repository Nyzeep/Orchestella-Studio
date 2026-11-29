package io.github.nyzeep.orchestella.runtime.distro;

import java.net.URI;

public final class OfficialUbuntuCatalogTest {
    public static void main(String[] arguments) {
        DistroManifest base = OfficialUbuntuCatalog.ubuntu();
        assertEquals("ubuntu", base.id());
        assertEquals("24.04", base.version());
        assertEquals("aarch64", base.architecture());
        assertEquals(
                URI.create(
                        "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"),
                base.source());
        assertEquals("ubuntu-base-24.04.5-base-arm64.tar.gz", base.rootfsFileName());
        assertEquals(
                "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
                base.sha256());
        assertEquals(29_936_675L, base.sizeBytes());

        DistroManifest umlFull = OfficialUbuntuCatalog.ubuntuUmlFull();
        assertEquals("ubuntu", umlFull.id());
        assertEquals("24.04", umlFull.version());
        assertEquals("aarch64", umlFull.architecture());
        assertEquals(
                URI.create(
                        "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"),
                umlFull.source());
        assertEquals("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz", umlFull.rootfsFileName());
        assertEquals(
                "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                umlFull.sha256());
        assertEquals(50_108_016L, umlFull.sizeBytes());
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError(
                    "pinned Ubuntu identity mismatch: expected=" + expected + ", actual=" + actual);
        }
    }
}
