package io.github.nyzeep.orchestella.runtime.distro;

/**
 * Pinned official Alpine 3.22.2 ARM64 minirootfs catalog entry for standalone UML fast-profile.
 *
 * <p>Intentionally not registered in {@link DistroCatalogRegistry#createDefault()} so the seven
 * QEMU-compatible official distributions and their {@link DistroFlavor} / {@link PackageManagerType}
 * invariants remain unchanged.
 */
public final class OfficialAlpineCatalog {
    private OfficialAlpineCatalog() {}

    public static DistroManifest alpineUmlFast() {
        return new DistroManifest(
                "alpine",
                "3.22.2",
                "aarch64",
                "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz",
                "alpine-minirootfs-3.22.2-aarch64.tar.gz",
                "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489",
                3_981_043L);
    }
}
