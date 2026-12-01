package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned AlmaLinux inputs for the stable catalog and the isolated UML full profile.
 *
 * <p>AlmaLinux publishes its ARM64 userspace only as an OCI image
 * ({@code quay.io/almalinuxorg/almalinux:9.9}) or as a qcow2 cloud image. Neither can be handed to
 * the provisioner directly, so the pinned artifact is the OCI platform layer converted into one
 * plain rootfs tarball by {@code tools/distro/build_rpm_uml_rootfs.py}: platform manifest, layer
 * digest, {@code config.rootfs.diff_ids}, layer order and OCI whiteouts are verified before the
 * bytes are written, and the conversion is byte-deterministic.
 *
 * <p>The recipe, the upstream digest chain and the inspection results live in
 * {@code tools/distro/almalinux-9.9-uml-arm64-rootfs.lock.json}; this manifest only records the
 * identity the runtime verifies. AlmaLinux ships systemd as {@code /usr/sbin/init}, so the image is
 * a native-init rootfs and needs no package derivation.
 */
public final class OfficialAlmaLinuxCatalog {
    public static final String VERSION = "9.9";
    public static final String ROOTFS_FILE_NAME =
            "AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz";
    public static final String ROOTFS_SHA256 =
            "ac25b1e954253abf6a1c8214c7ad96c6c99046c50f179dd53888e63ed5a8d951";
    public static final long ROOTFS_SIZE_BYTES = 68_561_576L;

    private OfficialAlmaLinuxCatalog() {}

    public static DistroManifest almalinux() {
        return new DistroManifest(
                "almalinux",
                "9",
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/AlmaLinux-9-Base-rootfs.tar.gz",
                "AlmaLinux-9-Base-rootfs.tar.gz",
                "ae65b206007f1635dfb045e9ac0e67dbdd9820c536115298b7e89cc078895d37",
                66_985_382L);
    }

    public static DistroManifest almalinuxUmlFull() {
        return new DistroManifest(
                "almalinux",
                VERSION,
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
                        + ROOTFS_FILE_NAME,
                ROOTFS_FILE_NAME,
                ROOTFS_SHA256,
                ROOTFS_SIZE_BYTES);
    }
}
