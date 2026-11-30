package io.github.nyzeep.orchestella.runtime.distro;

import java.net.URI;
import java.time.LocalDate;

/**
 * Pinned official catalog entry for Arch Linux ARM aarch64 rootfs.
 *
 * <p>Upstream publishes only a mutable {@code -latest} artifact, so the pinned copy is
 * self-hosted on the project's {@code distro-catalog-v1} release (snapshot 2026-10).
 * The detached upstream signature verifies the same pinned bytes.
 */
public final class OfficialArchCatalog {
    private OfficialArchCatalog() {}

    public static DistroManifest arch() {
        return new DistroManifest(
                "arch",
                "rolling",
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/ArchLinuxARM-aarch64-latest.tar.gz",
                "ArchLinuxARM-aarch64-latest.tar.gz",
                "42a4eeaa038994ffd31fa173256ef2f0ef511358eeb41b9ea1f8626391b9b319",
                829_367_415L,
                new DistroManifest.SignedSnapshot(
                        "2026-10",
                        URI.create("https://ca.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"),
                        LocalDate.of(2026, 8, 5),
                        "68B3537F39A313B3E574D06777193F152BDBE6A6",
                        "0157d8cd6261c85205931c766b754d6d56112b28800666fb64add1de192ebe11"));
    }
}
