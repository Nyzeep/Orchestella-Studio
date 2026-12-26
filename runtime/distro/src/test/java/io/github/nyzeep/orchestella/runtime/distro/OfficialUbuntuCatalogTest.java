package io.github.nyzeep.orchestella.runtime.distro;

import java.net.URI;
import java.util.List;

public final class OfficialUbuntuCatalogTest {
    private static final String R12_TRIAL_GZIP_SHA256 =
            "23f5a0462eaf2b9c30b63c8a118bd68e613d637f2347d35057f70693a4d8f935";
    private static final String R12_TRIAL_RAW_SHA256 =
            "5cd9eda8ee00df3f08ac72522ee994b7d4157f9e18d4b17887231326c7ffa032";

    public static void main(String[] arguments) {
        testUbuntu2404PinnedLegacyEntries();
        testUbuntu2604CloudImgExplicitIdentity();
        testResolveCodenameRejectsUnknownAndCrossVersionMappings();
        testRegistryCoexistenceKeepsLegacyUbuntuPinnedTo2404();
    }

    private static void testUbuntu2404PinnedLegacyEntries() {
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

    private static void testUbuntu2604CloudImgExplicitIdentity() {
        DistroManifest cloudImg = OfficialUbuntuCatalog.ubuntu2604CloudImg();
        assertEquals("ubuntu", cloudImg.id());
        assertEquals("26.04.1", cloudImg.version());
        assertEquals("aarch64", cloudImg.architecture());
        assertEquals(
                URI.create(
                        "https://cloud-images.ubuntu.com/releases/resolute/release-20261212/ubuntu-26.04-server-cloudimg-arm64-root.tar.xz"),
                cloudImg.source());
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", cloudImg.rootfsFileName());
        assertEquals(
                "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335",
                cloudImg.sha256());
        assertEquals(241_502_076L, cloudImg.sizeBytes());
        assertTrue(cloudImg.signedSnapshot() == null, "no fabricated detached signature metadata");
        assertTrue(
                !cloudImg.source().toString().startsWith("https://github.com/Nyzeep/"),
                "no fabricated GitHub Release URL for Ubuntu 26.04.1");
        assertTrue(!cloudImg.sha256().equals(R12_TRIAL_GZIP_SHA256), "must not reuse R12 ext4.gz digest");
        assertTrue(!cloudImg.sha256().equals(R12_TRIAL_RAW_SHA256), "must not reuse R12 raw ext4 digest");

        OfficialUbuntuCatalog.UbuntuReleaseIdentity baseId =
                OfficialUbuntuCatalog.qemuBase2404Identity();
        OfficialUbuntuCatalog.UbuntuReleaseIdentity uml24Id =
                OfficialUbuntuCatalog.umlFull2404Identity();
        OfficialUbuntuCatalog.UbuntuReleaseIdentity qa26Id =
                OfficialUbuntuCatalog.umlQa2604Identity();

        assertEquals("noble", baseId.codename());
        assertEquals("tar.gz", baseId.archiveFormat());
        assertEquals(OfficialUbuntuCatalog.SourceKind.RAW_CANONICAL_BASE, baseId.sourceKind());
        assertEquals(Boolean.FALSE, baseId.requiresLocalQaImport());

        assertEquals("noble", uml24Id.codename());
        assertEquals("tar.gz", uml24Id.archiveFormat());
        assertEquals("full-smp-arm64", uml24Id.kernelProfile());
        assertEquals(OfficialUbuntuCatalog.SourceKind.DERIVED_UML_TARBALL, uml24Id.sourceKind());
        assertEquals(Boolean.FALSE, uml24Id.requiresLocalQaImport());

        assertEquals("resolute", qa26Id.codename());
        assertEquals("26.04.1", qa26Id.version());
        assertEquals("tar.xz", qa26Id.archiveFormat());
        assertEquals("full-smp-arm64", qa26Id.kernelProfile());
        assertEquals(OfficialUbuntuCatalog.SourceKind.RAW_UPSTREAM_CLOUDIMG, qa26Id.sourceKind());
        assertEquals(Boolean.FALSE, qa26Id.requiresLocalQaImport());

        assertTrue(!baseId.sha256().equals(uml24Id.sha256()), "24.04 base vs derived digest must differ");
        assertTrue(!uml24Id.sha256().equals(qa26Id.sha256()), "24.04 vs 26.04.1 digest must differ");
        assertTrue(!uml24Id.rootfsFileName().equals(qa26Id.rootfsFileName()), "filenames must differ");
        assertTrue(!baseId.sha256().equals(qa26Id.sha256()), "base vs 26.04.1 digest must differ");
    }

    private static void testResolveCodenameRejectsUnknownAndCrossVersionMappings() {
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename(null));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename(""));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename("   "));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename("latest"));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename("24.04"));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename("24.04.5"));
        assertEquals("noble", OfficialUbuntuCatalog.resolveCodename("noble"));
        assertEquals("jammy", OfficialUbuntuCatalog.resolveCodename("22.04"));
        assertEquals("jammy", OfficialUbuntuCatalog.resolveCodename("jammy"));
        assertEquals("resolute", OfficialUbuntuCatalog.resolveCodename("26.04"));
        assertEquals("resolute", OfficialUbuntuCatalog.resolveCodename("26.04.1"));
        assertEquals("resolute", OfficialUbuntuCatalog.resolveCodename("resolute"));
        assertEquals("resolute", OfficialUbuntuCatalog.resolveCodename("RESOLUTE"));

        for (String invalid : List.of(
                "25.04", "26.10", "20.04", "99.04", "unknown", "focal", "26.04 noble", "24.04 resolute")) {
            assertThrowsIllegalArgument(invalid);
        }
    }

    private static void testRegistryCoexistenceKeepsLegacyUbuntuPinnedTo2404() {
        DistroCatalogRegistry registry = DistroCatalogRegistry.createDefault();
        assertEquals(7, registry.supportedDistroIds().size());
        assertEquals(7, registry.listAll().size());

        assertEquals("24.04", registry.get("ubuntu").version());
        assertEquals("24.04", registry.get("ubuntu", null).version());
        assertEquals("24.04", registry.get("ubuntu", "").version());
        assertEquals("24.04", registry.get("ubuntu", "latest").version());
        assertEquals("24.04", registry.get("ubuntu", "24.04").version());

        DistroManifest qa26 = registry.get("ubuntu", "26.04.1");
        assertTrue(qa26 != null, "registry must expose ubuntu@26.04.1");
        assertEquals("26.04.1", qa26.version());
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", qa26.rootfsFileName());
        assertTrue(registry.get("ubuntu", "26.10") == null, "unknown version must not fall back to 24.04");
        assertTrue(registry.get("ubuntu", "unknown") == null, "unknown version must return null");

        List<DistroManifest> ubuntuVersions = registry.listVersions("ubuntu");
        assertEquals(2, ubuntuVersions.size());
        assertEquals("24.04", ubuntuVersions.get(0).version());
        assertEquals("26.04.1", ubuntuVersions.get(1).version());
    }

    private static void assertThrowsIllegalArgument(String badVersion) {
        try {
            String resolved = OfficialUbuntuCatalog.resolveCodename(badVersion);
            throw new AssertionError(
                    "expected IllegalArgumentException for version='" + badVersion
                            + "', got codename='" + resolved + "'");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError(
                    "pinned Ubuntu identity mismatch: expected=" + expected + ", actual=" + actual);
        }
    }
}
