package io.github.nyzeep.orchestella.runtime.distro;

/** Dated Void release signed with the 20250202 release key. Only the musl rootfs is admitted. */
public final class OfficialVoidCatalog {
    // Isolated fixture built from guest-assets/agent/guest-agent.c, independent of the release initramfs.
    public static final String AGENT = "void-runit-agent";
    public static final long AGENT_SIZE = 663_560L;
    public static final String AGENT_SHA256 =
            "35d6643224662495d60ed3ac6dd59a32b2e0455c86445869bd9d6b1d6c312893";
    public static final String VERSION = "20250202-musl";
    public static final String REPOSITORY = "https://repo-default.voidlinux.org/current/aarch64";
    public static final String CONFIG = "/usr/share/xbps.d/00-repository-main.conf";
    private static final String FILE = "void-aarch64-musl-ROOTFS-20250202.tar.xz";
    private static final DistroManifest ROOTFS = new DistroManifest(
            "void", VERSION, "aarch64", "https://repo-default.voidlinux.org/live/20250202/" + FILE,
            FILE, "8f66e05401a953d151b3e82d132437840e0b24a51edff27f13202c9010dfa27d", 35_854_920L);

    private OfficialVoidCatalog() {}

    public static DistroManifest musl() {
        return ROOTFS;
    }
}
