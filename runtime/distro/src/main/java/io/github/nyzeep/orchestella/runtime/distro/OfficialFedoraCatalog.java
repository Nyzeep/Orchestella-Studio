package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned official catalog entry for Fedora 43 minimal rootfs (aarch64) and the Fedora 45 UML seed.
 *
 * <p>Fedora publishes its container <em>base</em> variants only as an OCI layout
 * ({@code Fedora-Container-Base-Generic-Minimal-43-1.6.aarch64.oci.tar.xz}), which this runtime
 * cannot unpack as a root filesystem, and those variants ship no {@code /sbin/init}. The
 * {@code Fedora-WSL-Base} release tarball is different: it is a signed release artifact that
 * carries the native systemd unit set, {@code /usr/lib/systemd/systemd} and a dnf5/rpm userspace,
 * so the bootable UML seed is derived from that release artifact instead of the container base.
 *
 * <p>The 43 entry stays exactly as uploaded to the immutable {@code distro-catalog-v1} release:
 * existing instances and their archives are pinned to that digest, so re-pointing it at 45 would
 * orphan them. The 45 UML seed is a separate manifest with its own digest and byte count.
 */
public final class OfficialFedoraCatalog {
    public static final String UML_FULL_VERSION = "45";
    public static final String UML_FULL_ROOTFS_FILE_NAME =
            "Fedora-45-1.4-aarch64-uml-rootfs.tar.gz";
    public static final String UML_FULL_ROOTFS_SHA256 =
            "21506706d0e7a524c6463e70367edb12f1c882e8c70541b4fe31668554d96989";
    public static final long UML_FULL_ROOTFS_SIZE_BYTES = 156_969_489L;

    private OfficialFedoraCatalog() {}

    public static DistroManifest fedora() {
        return new DistroManifest(
                "fedora",
                "43",
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/fedora-43-minimal-rootfs.tar.gz",
                "fedora-43-minimal-rootfs.tar.gz",
                "59327d988a136a185148842cf6625366e4815cb7e85d3d0802453c7b9e4af497",
                51_525_008L);
    }

    public static DistroManifest fedoraUmlFull() {
        return new DistroManifest(
                "fedora",
                UML_FULL_VERSION,
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/"
                        + UML_FULL_ROOTFS_FILE_NAME,
                UML_FULL_ROOTFS_FILE_NAME,
                UML_FULL_ROOTFS_SHA256,
                UML_FULL_ROOTFS_SIZE_BYTES);
    }
}
