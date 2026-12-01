package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned official catalog entry for openSUSE Leap 15.6 rootfs (aarch64) and the openSUSE Leap
 * 16.1 UML seed.
 *
 * <p>The 15.6 entry points at the publisher's own versioned Leap 15.6 Build19.146 appliance
 * tarball and stays unchanged for backward compatibility with existing instances pinned to that
 * digest.
 *
 * <p>The 16.1 UML seed is a separate manifest derived from the signed upstream
 * {@code opensuse-leap-image.aarch64-1.0.0-networkd-Build3.29.tar.xz} appliance tarball
 * (detached {@code .sha256.asc} verified against openSUSE Project Signing Key
 * {@code AD485664E901B867051AB15F35A2F86E29B700A4}), carrying native systemd and zypper.
 */
public final class OfficialOpenSuseCatalog {
    public static final String UML_FULL_VERSION = "16.1";
    public static final String UML_FULL_ROOTFS_FILE_NAME =
            "openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz";
    public static final String UML_FULL_ROOTFS_SHA256 =
            "dbe9dd5e4a6e1a6b5c901a2541c49246e95e7c5a132c413ef56f9275dcba099e";
    public static final long UML_FULL_ROOTFS_SIZE_BYTES = 49_786_864L;

    private OfficialOpenSuseCatalog() {}

    public static DistroManifest opensuse() {
        return new DistroManifest(
                "opensuse",
                "15.6",
                "aarch64",
                "https://download.opensuse.org/distribution/leap/15.6/appliances/opensuse-leap-image.aarch64-15.6.0-lxc-Build19.146.tar.xz",
                "opensuse-leap-image.aarch64-15.6.0-lxc-Build19.146.tar.xz",
                "19d113ae23948bdd499e1e4ea140694a674a578c4812636b9452b6b33d47ecad",
                34_208_284L);
    }

    public static DistroManifest opensuseUmlFull() {
        return new DistroManifest(
                "opensuse",
                UML_FULL_VERSION,
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
                        + UML_FULL_ROOTFS_FILE_NAME,
                UML_FULL_ROOTFS_FILE_NAME,
                UML_FULL_ROOTFS_SHA256,
                UML_FULL_ROOTFS_SIZE_BYTES);
    }
}
