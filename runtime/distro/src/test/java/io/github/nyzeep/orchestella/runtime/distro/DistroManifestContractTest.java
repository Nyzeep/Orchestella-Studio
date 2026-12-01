package io.github.nyzeep.orchestella.runtime.distro;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

/** Strategy-neutral, fail-closed rootfs input contract. */
public final class DistroManifestContractTest {
    private static final byte[] VERIFIED_ROOTFS = "official-rootfs-bytes".getBytes(StandardCharsets.US_ASCII);
    private static final String VERIFIED_SHA256 =
            "97c1faa80c4c83770a30e0b88f90d8a7ef0a11b7c18897e15fc3c4d413dfe927";

    private static final byte[] VERIFIED_DEBIAN_ROOTFS = "official-debian-rootfs-bytes".getBytes(StandardCharsets.US_ASCII);
    private static final String VERIFIED_DEBIAN_SHA256 =
            "62e6516791a9d7a798d64c4bafea5a2741969334ba465f71c324e9745f4e7f70";

    public static void main(String[] arguments) throws Exception {
        acceptsOnlyThePinnedInput();
        rejectsTamperedInputBeforeItCanBeProvisioned();
        rejectsADeclaredSizeMismatchBeforeItCanBeProvisioned();
        rejectsAChangingOrNonHttpsSource();
        acceptsOfficialDebianManifest();
        acceptsOfficialUbuntuUmlManifest();
        retainsStableRpmInputsForExistingInstances();
        acceptsOfficialOpenSuseUmlManifestWithDistinctLegacyRetention();
        identifiesTheSignedArchSnapshotWithoutChangingTheRollingVersion();
        verifiesDebianInputWhenShaAndSizeMatch();
        rejectsTamperedDebianInputBeforeItCanBeProvisioned();
        rejectsDebianDeclaredSizeMismatchBeforeItCanBeProvisioned();
    }

    private static void acceptsOnlyThePinnedInput() throws Exception {
        DistroManifest manifest = manifest();
        DistroManifest.VerifiedInput verified =
                manifest.requireVerified(
                        new ByteArrayInputStream(VERIFIED_ROOTFS), VERIFIED_ROOTFS.length);

        assertEquals("ubuntu", verified.distroId(), "distro identity");
        assertEquals(VERIFIED_SHA256, verified.sha256(), "verified digest");
        assertEquals((long) VERIFIED_ROOTFS.length, verified.sizeBytes(), "verified size");
    }

    private static void rejectsTamperedInputBeforeItCanBeProvisioned() throws Exception {
        DistroManifest manifest = manifest();
        byte[] tampered = "official-rootfs-bytfs".getBytes(StandardCharsets.US_ASCII);

        DistroManifest.InputRejectedException rejection =
                assertThrows(
                        DistroManifest.InputRejectedException.class,
                        () -> manifest.requireVerified(new ByteArrayInputStream(tampered), tampered.length),
                        "tampered rootfs must be rejected");

        assertEquals("rootfs-checksum-mismatch", rejection.reason(), "clear rejection reason");
    }

    private static void rejectsADeclaredSizeMismatchBeforeItCanBeProvisioned() throws Exception {
        DistroManifest manifest = manifest();

        DistroManifest.InputRejectedException rejection =
                assertThrows(
                        DistroManifest.InputRejectedException.class,
                        () ->
                                manifest.requireVerified(
                                         new ByteArrayInputStream(VERIFIED_ROOTFS),
                                         VERIFIED_ROOTFS.length - 1L),
                        "a short declared input must be rejected");

        assertEquals("rootfs-size-mismatch", rejection.reason(), "clear size rejection reason");
    }

    private static void rejectsAChangingOrNonHttpsSource() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new DistroManifest(
                                "ubuntu",
                                "24.04",
                                "aarch64",
                                "http://example.invalid/rootfs.tar.gz",
                                "rootfs.tar.gz",
                                VERIFIED_SHA256,
                                VERIFIED_ROOTFS.length),
                "non-HTTPS source must be rejected");
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new DistroManifest(
                                "ubuntu",
                                "24.04",
                                "aarch64",
                                "https://example.invalid/rootfs.tar.gz?latest=true",
                                "rootfs.tar.gz",
                                VERIFIED_SHA256,
                                VERIFIED_ROOTFS.length),
                "query-bearing source must be rejected");
    }

    private static void acceptsOfficialDebianManifest() {
        DistroManifest debian = OfficialDebianCatalog.debian();
        assertEquals("debian", debian.id(), "official debian id");
        assertEquals("13", debian.version(), "official debian version");
        assertEquals("aarch64", debian.architecture(), "official debian architecture");
        assertEquals("debian-13-rootfs.tar.xz", debian.rootfsFileName(), "official debian rootfs file name");
        assertEquals(
                "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
                debian.sha256(),
                "official debian sha256");
        assertEquals(90_346_224L, debian.sizeBytes(), "official debian sizeBytes");
    }

    private static void acceptsOfficialUbuntuUmlManifest() {
        DistroManifest ubuntuUml = OfficialUbuntuCatalog.ubuntuUmlFull();
        assertEquals("ubuntu", ubuntuUml.id(), "official ubuntu uml id");
        assertEquals("24.04", ubuntuUml.version(), "official ubuntu uml version");
        assertEquals("aarch64", ubuntuUml.architecture(), "official ubuntu uml architecture");
        assertEquals(
                "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                ubuntuUml.rootfsFileName(),
                "official ubuntu uml rootfs file name");
        assertEquals(
                "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                ubuntuUml.sha256(),
                "official ubuntu uml sha256");
        assertEquals(50_108_016L, ubuntuUml.sizeBytes(), "official ubuntu uml sizeBytes");
    }

    private static void retainsStableRpmInputsForExistingInstances() {
        DistroCatalogRegistry registry = DistroCatalogRegistry.createDefault();
        DistroManifest rocky = registry.require("rocky");
        assertEquals("9.6", rocky.version(), "existing Rocky instance version");
        assertEquals("Rocky-9-Container-Base-9.6-20250531.0.aarch64.tar.xz",
                rocky.rootfsFileName(), "existing Rocky input filename");
        assertEquals("257534a55c3422b91cf1bf2dfcd02a752d3b2661902b76350b7a9ca39cc27edb",
                rocky.sha256(), "existing Rocky provisioning evidence digest");
        DistroManifest alma = registry.require("almalinux");
        assertEquals("9", alma.version(), "existing AlmaLinux instance version");
        assertEquals("AlmaLinux-9-Base-rootfs.tar.gz", alma.rootfsFileName(), "existing AlmaLinux input filename");
        assertEquals("ae65b206007f1635dfb045e9ac0e67dbdd9820c536115298b7e89cc078895d37",
                alma.sha256(), "existing AlmaLinux provisioning evidence digest");
        DistroManifest opensuseLegacy = registry.require("opensuse");
        assertEquals("15.6", opensuseLegacy.version(), "existing openSUSE instance version");
        assertEquals("opensuse-leap-image.aarch64-15.6.0-lxc-Build19.146.tar.xz",
                opensuseLegacy.rootfsFileName(), "existing openSUSE input filename");
        assertEquals("19d113ae23948bdd499e1e4ea140694a674a578c4812636b9452b6b33d47ecad",
                opensuseLegacy.sha256(), "existing openSUSE provisioning evidence digest");
        assertEquals(34_208_284L, opensuseLegacy.sizeBytes(), "existing openSUSE sizeBytes");
    }

    private static void acceptsOfficialOpenSuseUmlManifestWithDistinctLegacyRetention() {
        DistroManifest legacy = OfficialOpenSuseCatalog.opensuse();
        DistroManifest umlFull = OfficialOpenSuseCatalog.opensuseUmlFull();
        assertEquals("opensuse", umlFull.id(), "official openSUSE uml id");
        assertEquals("16.1", umlFull.version(), "official openSUSE uml version");
        assertEquals("aarch64", umlFull.architecture(), "official openSUSE uml architecture");
        assertEquals(
                "openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz",
                umlFull.rootfsFileName(),
                "official openSUSE uml rootfs file name");
        assertEquals(
                "dbe9dd5e4a6e1a6b5c901a2541c49246e95e7c5a132c413ef56f9275dcba099e",
                umlFull.sha256(),
                "official openSUSE uml sha256");
        assertEquals(49_786_864L, umlFull.sizeBytes(), "official openSUSE uml sizeBytes");
        if (legacy.version().equals(umlFull.version())
                || legacy.rootfsFileName().equals(umlFull.rootfsFileName())
                || legacy.sha256().equals(umlFull.sha256())) {
            throw new AssertionError("openSUSE UML full seed must stay distinct from legacy Leap 15.6 manifest");
        }
    }

    private static void identifiesTheSignedArchSnapshotWithoutChangingTheRollingVersion() {
        DistroManifest arch = OfficialArchCatalog.arch();
        assertEquals("rolling", arch.version(), "legacy Arch version");
        assertEquals("2026-10", arch.signedSnapshot().id(), "frozen Arch input identity");
        assertEquals(LocalDate.of(2026, 8, 5), arch.signedSnapshot().signedOn(), "upstream signing date");
        assertEquals(
                "68B3537F39A313B3E574D06777193F152BDBE6A6",
                arch.signedSnapshot().signerFingerprint(),
                "official Arch rootfs signing key");
        assertEquals(
                "https://ca.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
                arch.signedSnapshot().upstreamArchive().toString(),
                "official archive discovery source");
        assertEquals(829_367_415L, arch.sizeBytes(), "frozen archive byte count");
        assertEquals(null, OfficialUbuntuCatalog.ubuntu().signedSnapshot(), "non-snapshot manifest");
    }

    private static void verifiesDebianInputWhenShaAndSizeMatch() throws Exception {
        DistroManifest manifest = debianManifest();
        DistroManifest.VerifiedInput verified =
                manifest.requireVerified(
                        new ByteArrayInputStream(VERIFIED_DEBIAN_ROOTFS), VERIFIED_DEBIAN_ROOTFS.length);

        assertEquals("debian", verified.distroId(), "debian distro identity");
        assertEquals(VERIFIED_DEBIAN_SHA256, verified.sha256(), "verified debian digest");
        assertEquals((long) VERIFIED_DEBIAN_ROOTFS.length, verified.sizeBytes(), "verified debian size");
    }

    private static void rejectsTamperedDebianInputBeforeItCanBeProvisioned() throws Exception {
        DistroManifest manifest = debianManifest();
        byte[] tampered = "official-debian-rootfs-bytex".getBytes(StandardCharsets.US_ASCII);

        DistroManifest.InputRejectedException rejection =
                assertThrows(
                        DistroManifest.InputRejectedException.class,
                        () -> manifest.requireVerified(new ByteArrayInputStream(tampered), tampered.length),
                        "tampered debian rootfs must be rejected");

        assertEquals("rootfs-checksum-mismatch", rejection.reason(), "clear rejection reason");
    }

    private static void rejectsDebianDeclaredSizeMismatchBeforeItCanBeProvisioned() throws Exception {
        DistroManifest manifest = debianManifest();

        DistroManifest.InputRejectedException rejection =
                assertThrows(
                        DistroManifest.InputRejectedException.class,
                        () ->
                                manifest.requireVerified(
                                        new ByteArrayInputStream(VERIFIED_DEBIAN_ROOTFS),
                                        VERIFIED_DEBIAN_ROOTFS.length + 1L),
                        "an oversized declared debian input must be rejected");

        assertEquals("rootfs-size-mismatch", rejection.reason(), "clear size rejection reason");
    }

    private static DistroManifest debianManifest() {
        return new DistroManifest(
                "debian",
                "13",
                "aarch64",
                "https://example.invalid/rootfs.tar.xz",
                "rootfs.tar.xz",
                VERIFIED_DEBIAN_SHA256,
                VERIFIED_DEBIAN_ROOTFS.length);
    }

    private static DistroManifest manifest() {
        return new DistroManifest(
                "ubuntu",
                "24.04",
                "aarch64",
                "https://example.invalid/ubuntu-base-24.04-base-arm64.tar.gz",
                "ubuntu-base-24.04-base-arm64.tar.gz",
                VERIFIED_SHA256,
                VERIFIED_ROOTFS.length);
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(description + ": expected=" + expected + ", actual=" + actual);
        }
    }

    private static <T extends Throwable> T assertThrows(
            Class<T> type, ThrowingRunnable operation, String description) {
        try {
            operation.run();
        } catch (Throwable throwable) {
            if (type.isInstance(throwable)) {
                return type.cast(throwable);
            }
            throw new AssertionError(description + ": unexpected exception", throwable);
        }
        throw new AssertionError(description + ": expected exception " + type.getName());
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
