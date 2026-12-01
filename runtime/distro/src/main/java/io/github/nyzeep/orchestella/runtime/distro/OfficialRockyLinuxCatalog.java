package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned Rocky Linux inputs for the stable catalog and the isolated UML full profile.
 *
 * <p>The UML 9.9 input contains native systemd from a pinned, offline Rocky BaseOS RPM
 * transaction on top of the release-signed Rocky OCI base. The unmodified 9.9 container base
 * has no init executable and is not selectable by the UML provisioner. The stable 9.6 input
 * keeps its original digest for existing instances and their archives.
 */
public final class OfficialRockyLinuxCatalog {
    public static final String VERSION = "9.9";
    public static final String ROOTFS_FILE_NAME =
            "Rocky-9.9-20261112.0.aarch64-uml-systemd-rootfs.tar.gz";
    public static final String ROOTFS_SHA256 =
            "207290726fb9e73a4c99c3d7cb6800f3274ead7c35389348bdff86420f037411";
    public static final long ROOTFS_SIZE_BYTES = 75_305_955L;

    private static final String LEGACY_96_FILE_NAME =
            "Rocky-9-Container-Base-9.6-20250531.0.aarch64.tar.xz";

    private OfficialRockyLinuxCatalog() {}

    public static DistroManifest rocky() {
        return new DistroManifest(
                "rocky",
                "9.6",
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
                        + LEGACY_96_FILE_NAME,
                LEGACY_96_FILE_NAME,
                "257534a55c3422b91cf1bf2dfcd02a752d3b2661902b76350b7a9ca39cc27edb",
                50_342_584L);
    }

    public static DistroManifest rockyUmlFull() {
        return new DistroManifest(
                "rocky",
                VERSION,
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
                        + ROOTFS_FILE_NAME,
                ROOTFS_FILE_NAME,
                ROOTFS_SHA256,
                ROOTFS_SIZE_BYTES);
    }

}
