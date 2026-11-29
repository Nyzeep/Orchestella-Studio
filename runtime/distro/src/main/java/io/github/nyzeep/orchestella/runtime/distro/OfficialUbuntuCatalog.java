package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned official catalog entry for Ubuntu 24.04 LTS (Noble Numbat) minimal rootfs.
 */
public final class OfficialUbuntuCatalog {
    private OfficialUbuntuCatalog() {}

    public static DistroManifest ubuntu() {
        return new DistroManifest(
                "ubuntu",
                "24.04",
                "aarch64",
                "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                "ubuntu-base-24.04.5-base-arm64.tar.gz",
                "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
                29_936_675L);
    }

    /**
     * Pinned systemd-capable Ubuntu 24.04.5 LTS ARM64 rootfs derived from {@link #ubuntu()} via
     * signed APT ({@code tools/distro/build_ubuntu_2404_uml_rootfs.sh}) for UML full-profile.
     */
    public static DistroManifest ubuntuUmlFull() {
        return new DistroManifest(
                "ubuntu",
                "24.04",
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                50_108_016L);
    }
}
