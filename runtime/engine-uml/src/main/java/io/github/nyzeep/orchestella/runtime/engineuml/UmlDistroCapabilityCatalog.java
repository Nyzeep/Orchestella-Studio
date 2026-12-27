package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.distro.OfficialAlmaLinuxCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialArchCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialFedoraCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialOpenSuseCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialRockyLinuxCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Single source of truth for UML kernel-profile distro creatability gates (W3-02 / R-02).
 *
 * <p>Every verdict binds a pinned distro tarball digest/size and explicit kernel capability
 * gaps observed against {@code Raymer8639/linux-um-arm64 um-arm64-v0.3.0}
 * ({@code defconfig-fast} and {@code defconfig-full}).
 * Only distros passing every profile gate are marked {@link DistroProfileStatus#CREATABLE}.
 */
public final class UmlDistroCapabilityCatalog {
    public enum KernelProfile {
        FAST_UP_ARM64,
        FULL_SMP_ARM64
    }

    public enum DistroProfileStatus {
        CREATABLE,
        QA_CANDIDATE,
        REFUSED
    }

    public enum KernelRequirementGap {
        MISSING_CGROUP_MEMCG,
        MISSING_CGROUP_PIDS,
        MISSING_USER_NS,
        MISSING_PID_NS,
        MISSING_AUTOFS_FS,
        MISSING_BPF_SYSCALL,
        MISSING_PSI,
        MISSING_SECURITY_LANDLOCK,
        MISSING_BUSYBOX_INIT_CONTRACT,
        MISSING_SECURITY_SELINUX,
        UNVERIFIED_ON_PROFILE
    }

    public record DistroGateVerdict(
            String distroId,
            String version,
            KernelProfile profile,
            DistroProfileStatus status,
            String expectedFileName,
            String expectedSha256,
            long expectedSizeBytes,
            List<KernelRequirementGap> missingRequirements,
            String summary,
            DistroManifest.SignedSnapshot signedSnapshot,
            int requiredHostPageSizeBytes) {
        public DistroGateVerdict {
            Objects.requireNonNull(distroId, "distroId");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(profile, "profile");
            Objects.requireNonNull(status, "status");
            missingRequirements = List.copyOf(Objects.requireNonNull(missingRequirements, "missingRequirements"));
            summary = summary == null ? "" : summary;
        }

        public DistroGateVerdict(
                String distroId,
                String version,
                KernelProfile profile,
                DistroProfileStatus status,
                String expectedFileName,
                String expectedSha256,
                long expectedSizeBytes,
                List<KernelRequirementGap> missingRequirements,
                String summary) {
            this(distroId, version, profile, status, expectedFileName, expectedSha256,
                    expectedSizeBytes, missingRequirements, summary, null, 0);
        }

        public boolean isCreatable() {
            return status == DistroProfileStatus.CREATABLE;
        }

        public boolean canRunInQa(boolean candidateValidationAllowed) {
            return isCreatable() || (candidateValidationAllowed && status == DistroProfileStatus.QA_CANDIDATE);
        }

        public boolean allowsHostPageSize(int pageSizeBytes) {
            return requiredHostPageSizeBytes == 0 || requiredHostPageSizeBytes == pageSizeBytes;
        }
    }

    public static final class DistroNotCreatableException extends IOException {
        private static final long serialVersionUID = 1L;
        private final DistroGateVerdict verdict;

        public DistroNotCreatableException(DistroGateVerdict verdict) {
            super("distro '" + verdict.distroId() + "' refused on " + verdict.profile() + ": " + verdict.summary());
            this.verdict = Objects.requireNonNull(verdict, "verdict");
        }

        public DistroGateVerdict verdict() {
            return verdict;
        }
    }

    public record PackageManagerSpec(
            String id,
            String commandName,
            String displayLabel,
            String configPath,
            String expectedPrimaryRepository,
            boolean defaultSignatureVerificationRequired) {
        public PackageManagerSpec {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(commandName, "commandName");
            Objects.requireNonNull(displayLabel, "displayLabel");
            Objects.requireNonNull(configPath, "configPath");
            Objects.requireNonNull(expectedPrimaryRepository, "expectedPrimaryRepository");
        }
    }

    private static final Map<String, PackageManagerSpec> PACKAGE_MANAGER_SPECS = Map.of(
            "void",
            new PackageManagerSpec("void-xbps", "xbps-install", "Void XBPS (musl)",
                    OfficialVoidCatalog.CONFIG, OfficialVoidCatalog.REPOSITORY, true),
            "alpine",
            new PackageManagerSpec(
                    "alpine-apk",
                    "apk",
                    "Alpine apk (apk-tools)",
                    "/etc/apk/repositories",
                    "https://dl-cdn.alpinelinux.org/alpine/v3.22/main",
                    true),
            "debian",
            new PackageManagerSpec(
                    "debian-apt",
                    "apt-get",
                    "Debian APT",
                    "/etc/apt/sources.list",
                    "http://deb.debian.org/debian/",
                    true),
            "ubuntu",
            new PackageManagerSpec(
                    "ubuntu-apt",
                    "apt-get",
                    "Ubuntu APT",
                    "/etc/apt/sources.list",
                    "http://ports.ubuntu.com/ubuntu-ports/",
                    true),
            "almalinux",
            new PackageManagerSpec(
                    "almalinux-dnf",
                    "dnf",
                    "AlmaLinux DNF",
                    "/etc/dnf/dnf.conf",
                    "https://repo.almalinux.org/almalinux/9/BaseOS/aarch64/os/",
                    true),
            "rocky",
            new PackageManagerSpec(
                    "rocky-dnf",
                    "dnf",
                    "Rocky Linux DNF",
                    "/etc/dnf/dnf.conf",
                    "https://dl.rockylinux.org/pub/rocky/9/BaseOS/aarch64/os/",
                    true),
            "fedora",
            new PackageManagerSpec(
                    "fedora-dnf5",
                    "dnf5",
                    "Fedora DNF5",
                    "/etc/dnf/dnf.conf",
                    "https://dl.fedoraproject.org/pub/fedora/linux/",
                    true),
            "opensuse",
            new PackageManagerSpec(
                    "opensuse-zypper",
                    "zypper",
                    "openSUSE Zypper",
                    "/usr/etc/zypp/zypp.conf",
                    "https://download.opensuse.org/distribution/leap/16.1/repo/oss/",
                    true));

    private static final PackageManagerSpec UBUNTU_2604_PACKAGE_MANAGER_SPEC =
            new PackageManagerSpec(
                    "ubuntu-apt-deb822",
                    "apt-get",
                    "Ubuntu 26.04.1 APT (Deb822)",
                    "/etc/apt/sources.list.d/ubuntu.sources",
                    "https://archive.ubuntu.com/ubuntu/",
                    true);

    public static PackageManagerSpec packageManagerSpecFor(String distroId) {
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
        if (OfficialUbuntuCatalog.isUbuntu2604Selector(normalized)) {
            return UBUNTU_2604_PACKAGE_MANAGER_SPEC;
        }
        return PACKAGE_MANAGER_SPECS.get(normalized);
    }

    public static PackageManagerSpec packageManagerSpecFor(String distroId, String version) {
        if (OfficialUbuntuCatalog.isUbuntu2604(distroId, version)) {
            return UBUNTU_2604_PACKAGE_MANAGER_SPEC;
        }
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
        if ("ubuntu".equals(normalized) && !OfficialUbuntuCatalog.isLegacyUbuntu2404Version(version)) {
            return null;
        }
        return packageManagerSpecFor(distroId);
    }

    private static final Map<String, DistroManifest> RPM_FULL_PROFILE_MANIFESTS = Map.of(
            "almalinux", OfficialAlmaLinuxCatalog.almalinuxUmlFull(),
            "rocky", OfficialRockyLinuxCatalog.rockyUmlFull(),
            "fedora", OfficialFedoraCatalog.fedoraUmlFull(),
            "opensuse", OfficialOpenSuseCatalog.opensuseUmlFull());

    /** Native-init RPM seeds used by the full-profile QA path. */
    public static DistroManifest rpmFullProfileManifest(String distroId) {
        return distroId == null ? null : RPM_FULL_PROFILE_MANIFESTS.get(
                distroId.trim().toLowerCase(Locale.ROOT));
    }

    private static final Map<String, DistroGateVerdict> FAST_UP_VERDICTS = Map.of(
            "alpine",
            new DistroGateVerdict(
                    "alpine",
                    "3.22.2",
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.CREATABLE,
                    "alpine-minirootfs-3.22.2-aarch64.tar.gz",
                    "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489",
                    3_981_043L,
                    List.of(),
                    "Alpine 3.22.2 minirootfs uses BusyBox /um-command.sh init (non-OpenRC) + ext4 ubd0 + signed Alpine apk (apk-tools, v3.22/main) on fast-up-arm64."),
            "debian",
            new DistroGateVerdict(
                    "debian",
                    "13",
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    "debian-13-rootfs.tar.xz",
                    "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
                    90_346_224L,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT),
                    "Debian 13 requires systemd (MEMCG/CGROUP_PIDS/USER_NS/PID_NS/AUTOFS_FS/BPF_SYSCALL/PSI) and lacks /bin/busybox for embedded init."),
            "ubuntu",
            new DistroGateVerdict(
                    "ubuntu",
                    "24.04",
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                    "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                    50_108_016L,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT),
                    "Ubuntu 24.04 LTS requires systemd (MEMCG/CGROUP_PIDS/USER_NS/PID_NS/AUTOFS_FS/BPF_SYSCALL/PSI) and lacks /bin/busybox for embedded init."),
            "arch",
            manifestVerdict(OfficialArchCatalog.arch(),
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    0,
                    List.of(
                            KernelRequirementGap.MISSING_SECURITY_LANDLOCK,
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT),
                    "Arch Linux ARM requires CONFIG_SECURITY_LANDLOCK (pacman sandbox fails with ENOSYS on fast-profile), systemd cgroup/ns stack, and lacks /bin/busybox."),
            "almalinux",
            manifestVerdict(rpmFullProfileManifest("almalinux"),
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    0,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "AlmaLinux 9.9 is a systemd/RPM userspace: fast-up-arm64 lacks the cgroup, namespace, autofs, bpf and PSI options systemd needs, the kernel has no SELinux LSM, and the rootfs carries no /bin/busybox init contract."),
            "rocky",
            manifestVerdict(rpmFullProfileManifest("rocky"),
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    0,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "Rocky Linux 9.9 with native systemd needs the full-profile cgroup, namespace, autofs, BPF and PSI features. The fast kernel lacks those features and the SELinux LSM."),
            "fedora",
            manifestVerdict(rpmFullProfileManifest("fedora"),
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    0,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "Fedora 45 carries native systemd and dnf5: fast-up-arm64 lacks the cgroup, namespace, autofs, bpf and PSI options systemd needs, the kernel has no SELinux LSM, and the rootfs carries no /bin/busybox init contract."),
            "opensuse",
            manifestVerdict(rpmFullProfileManifest("opensuse"),
                    KernelProfile.FAST_UP_ARM64,
                    DistroProfileStatus.REFUSED,
                    0,
                    List.of(
                            KernelRequirementGap.MISSING_CGROUP_MEMCG,
                            KernelRequirementGap.MISSING_CGROUP_PIDS,
                            KernelRequirementGap.MISSING_USER_NS,
                            KernelRequirementGap.MISSING_PID_NS,
                            KernelRequirementGap.MISSING_AUTOFS_FS,
                            KernelRequirementGap.MISSING_BPF_SYSCALL,
                            KernelRequirementGap.MISSING_PSI,
                            KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "openSUSE Leap 16.1 carries native systemd and zypper: fast-up-arm64 lacks the cgroup, namespace, autofs, bpf and PSI options systemd needs, the kernel has no SELinux LSM, and the rootfs carries no /bin/busybox init contract."));

    private static final Map<String, DistroGateVerdict> FULL_SMP_VERDICTS = Map.of(
            "alpine",
            new DistroGateVerdict(
                    "alpine",
                    "3.22.2",
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.CREATABLE,
                    "alpine-minirootfs-3.22.2-aarch64.tar.gz",
                    "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489",
                    3_981_043L,
                    List.of(),
                    "Alpine 3.22.2 minirootfs uses BusyBox /um-command.sh init (non-OpenRC) + ext4 ubd0 + signed Alpine apk (apk-tools, v3.22/main) on full-smp-arm64."),
            "debian",
            new DistroGateVerdict(
                    "debian",
                    "13",
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.CREATABLE,
                    "debian-13-rootfs.tar.xz",
                    "e4d504e13e43a384227639b74391ef164a67d916aa8f8a9871ecd73dc577db91",
                    90_346_224L,
                    List.of(),
                    "Debian 13 (trixie) rootfs .tar.xz with native systemd /sbin/init is verified creatable on full-profile."),
            "ubuntu",
            new DistroGateVerdict(
                    "ubuntu",
                    "24.04",
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.CREATABLE,
                    "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                    "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                    50_108_016L,
                    List.of(),
                    "Ubuntu 24.04.5 LTS (noble) derived .tar.gz rootfs with native systemd /sbin/init is verified creatable on full-profile."),
            "arch",
            manifestVerdict(OfficialArchCatalog.arch(),
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.QA_CANDIDATE,
                    4096,
                    List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE),
                    "Arch Linux ARM is a signed 4 KB full-profile QA candidate pending default pacman sandbox, upgrade, and restore validation."),
            "almalinux",
            manifestVerdict(rpmFullProfileManifest("almalinux"),
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.QA_CANDIDATE,
                    4096,
                    List.of(
                            KernelRequirementGap.UNVERIFIED_ON_PROFILE,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "AlmaLinux 9.9 Container Base with native systemd and signed DNF repositories is a 4 KB full-profile QA candidate. SELinux policy enforcement requires kernel support and a userspace policy."),
            "rocky",
            manifestVerdict(rpmFullProfileManifest("rocky"),
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.QA_CANDIDATE,
                    4096,
                    List.of(
                            KernelRequirementGap.UNVERIFIED_ON_PROFILE,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "Rocky Linux 9.9 derived from its signed release with a pinned BaseOS systemd transaction is a 4 KB full-profile QA candidate. SELinux policy enforcement requires kernel support and a userspace policy."),
            "fedora",
            manifestVerdict(rpmFullProfileManifest("fedora"),
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.CREATABLE,
                    4096,
                    List.of(KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "Fedora 45: project conversion of the signed Fedora-WSL-Base release. 4 KiB full profile, systemd and dnf5 with signed RPMs. No SELinux enforcement."),
            "opensuse",
            manifestVerdict(rpmFullProfileManifest("opensuse"),
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.QA_CANDIDATE,
                    4096,
                    List.of(
                            KernelRequirementGap.UNVERIFIED_ON_PROFILE,
                            KernelRequirementGap.MISSING_SECURITY_SELINUX),
                    "openSUSE Leap 16.1 derived from its signed networkd appliance tarball is a 4 KB full-profile QA candidate: native systemd (/sbin/init -> /usr/lib/systemd/systemd) and zypper over signed RPMs. The seed archive ships no SELinux policy store, and the full-profile kernel exposes no SELinux LSM."));

    private static DistroGateVerdict manifestVerdict(
            DistroManifest manifest,
            KernelProfile profile,
            DistroProfileStatus status,
            int requiredHostPageSizeBytes,
            List<KernelRequirementGap> gaps,
            String summary) {
        return new DistroGateVerdict(
                manifest.id(),
                manifest.version(),
                profile,
                status,
                manifest.rootfsFileName(),
                manifest.sha256(),
                manifest.sizeBytes(),
                gaps,
                summary,
                manifest.signedSnapshot(),
                requiredHostPageSizeBytes);
    }

    private static final DistroGateVerdict UBUNTU_2604_FAST_VERDICT = manifestVerdict(
            OfficialUbuntuCatalog.ubuntu2604CloudImg(),
            KernelProfile.FAST_UP_ARM64,
            DistroProfileStatus.REFUSED,
            0,
            List.of(
                    KernelRequirementGap.MISSING_CGROUP_MEMCG,
                    KernelRequirementGap.MISSING_CGROUP_PIDS,
                    KernelRequirementGap.MISSING_USER_NS,
                    KernelRequirementGap.MISSING_PID_NS,
                    KernelRequirementGap.MISSING_AUTOFS_FS,
                    KernelRequirementGap.MISSING_BPF_SYSCALL,
                    KernelRequirementGap.MISSING_PSI,
                    KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT),
            "Ubuntu 26.04.1 LTS (resolute) cloudimg requires systemd (MEMCG/CGROUP_PIDS/USER_NS/PID_NS/AUTOFS_FS/BPF_SYSCALL/PSI) and lacks /bin/busybox for embedded init.");

    private static final DistroGateVerdict UBUNTU_2604_FULL_VERDICT = manifestVerdict(
            OfficialUbuntuCatalog.ubuntu2604CloudImg(),
            KernelProfile.FULL_SMP_ARM64,
            DistroProfileStatus.CREATABLE,
            4096,
            List.of(),
            "Ubuntu 26.04.1 LTS (resolute) cloudimg: 4 KiB full profile, native systemd and Deb822 Signed-By APT. Pinned to the signed Canonical release-20261212 digest.");

    private static final DistroRuntimeSpec UBUNTU_2604_RUNTIME_SPEC = new DistroRuntimeSpec(
            UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ,
            "/sbin/init",
            true,
            true,
            1024,
            UmlInstanceRootfsProvisioner.DEFAULT_UBUNTU_2604_PROVISION_TIMEOUT_MS);

    private static final DistroGateVerdict VOID_FULL = manifestVerdict(
            OfficialVoidCatalog.musl(), KernelProfile.FULL_SMP_ARM64, DistroProfileStatus.QA_CANDIDATE,
            4096, List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE),
            "Void Linux musl uses runit and XBPS on isolated full-profile QA only.");

    private UmlDistroCapabilityCatalog() {}

    /** Separate opt-in entries. Persist the family and exact version, never the UI selector. */
    public enum VersionedInstall {
        RESOLUTE(OfficialUbuntuCatalog.UBUNTU_2604_ALIAS, OfficialUbuntuCatalog.ubuntu2604CloudImg()),
        FEDORA_45("fedora-45", OfficialFedoraCatalog.fedoraUmlFull()),
        VOID_MUSL("void", OfficialVoidCatalog.musl());

        private final String selector;
        private final DistroManifest seed;

        VersionedInstall(String selector, DistroManifest seed) {
            this.selector = selector;
            this.seed = seed;
        }

        public String selector() { return selector; }
        public DistroManifest seed() { return seed; }
        public DistroGateVerdict verdict() {
            return evaluate(seed.id(), seed.version(), KernelProfile.FULL_SMP_ARM64);
        }

        public boolean availableInBuild(boolean fullBundled, boolean isolatedQa, boolean qaAllowed) {
            return fullBundled && (isolatedQa ? qaAllowed : verdict().isCreatable());
        }

        /** The older Ubuntu and Fedora QA suites still require their root console. */
        public boolean usesUserConsole(boolean isolatedQa) {
            return !isolatedQa || this == VOID_MUSL;
        }

        public static VersionedInstall resolve(String id, String version) {
            if (OfficialUbuntuCatalog.isUbuntu2604(id, version)) return RESOLUTE;
            for (VersionedInstall entry : values()) {
                if ((entry.selector.equals(id) && version == null)
                        || ((entry.selector.equals(id) || entry.seed.id().equals(id))
                                && entry.seed.version().equals(version))) return entry;
            }
            return null;
        }
    }

    /** UML-specific archives have no interchangeable QEMU image. */
    public static DistroManifest versionedSeed(String id, String version) {
        VersionedInstall install = VersionedInstall.resolve(id, version);
        return install == null ? null : install.seed();
    }

    public static DistroGateVerdict evaluate(String distroId, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
        if (OfficialUbuntuCatalog.isUbuntu2604Selector(normalized)) {
            return profile == KernelProfile.FULL_SMP_ARM64
                    ? UBUNTU_2604_FULL_VERDICT
                    : UBUNTU_2604_FAST_VERDICT;
        }
        if ("void".equals(normalized) && profile == KernelProfile.FULL_SMP_ARM64) {
            return VOID_FULL;
        }
        if (VersionedInstall.FEDORA_45.selector().equals(normalized)) normalized = "fedora";
        Map<String, DistroGateVerdict> verdicts =
                profile == KernelProfile.FULL_SMP_ARM64 ? FULL_SMP_VERDICTS : FAST_UP_VERDICTS;
        DistroGateVerdict known = verdicts.get(normalized);
        if (known != null) {
            return known;
        }
        return new DistroGateVerdict(
                normalized.isEmpty() ? "unknown" : normalized,
                "unknown",
                profile,
                DistroProfileStatus.REFUSED,
                null,
                null,
                -1L,
                List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE),
                "Distribution '" + normalized + "' has not passed UML " + profile + " verification gates.");
    }

    /**
     * Evaluates an explicit {@code (distroId, version)} identity against {@code profile}. Legacy
     * versionless Ubuntu stays pinned to 24.04 ({@code noble}); unknown explicit Ubuntu versions
     * fail closed as {@link DistroProfileStatus#REFUSED} instead of falling back to 24.04.
     */
    public static DistroGateVerdict evaluate(String distroId, String version, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
        if (OfficialUbuntuCatalog.isUbuntu2604(normalized, version)) {
            return profile == KernelProfile.FULL_SMP_ARM64
                    ? UBUNTU_2604_FULL_VERDICT
                    : UBUNTU_2604_FAST_VERDICT;
        }
        if (("fedora".equals(normalized) || VersionedInstall.FEDORA_45.selector().equals(normalized))
                && version != null && !OfficialFedoraCatalog.UML_FULL_VERSION.equals(version)) {
            return new DistroGateVerdict("fedora", version.isBlank() ? "unknown" : version, profile,
                    DistroProfileStatus.REFUSED, null, null, -1L,
                    List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE), "Unverified Fedora UML release.");
        }
        if ("void".equals(normalized) && versionedSeed(normalized, version) == null) {
            return new DistroGateVerdict(normalized, version.isBlank() ? "unknown" : version, profile,
                    DistroProfileStatus.REFUSED, null, null, -1L,
                    List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE), "Unverified Void release or libc.");
        }
        if ("ubuntu".equals(normalized) || OfficialUbuntuCatalog.isUbuntu2604Selector(normalized)) {
            if ("ubuntu".equals(normalized) && OfficialUbuntuCatalog.isLegacyUbuntu2404Version(version)) {
                return evaluate("ubuntu", profile);
            }
            return new DistroGateVerdict(
                    "ubuntu",
                    version == null || version.isBlank() ? "unknown" : version.trim(),
                    profile,
                    DistroProfileStatus.REFUSED,
                    null,
                    null,
                    -1L,
                    List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE),
                    "Ubuntu version '" + version + "' has not passed UML " + profile
                            + " verification gates and will not fall back to 24.04 (noble).");
        }
        return evaluate(distroId, profile);
    }

    public static DistroGateVerdict requireCreatable(String distroId, KernelProfile profile)
            throws DistroNotCreatableException {
        DistroGateVerdict verdict = evaluate(distroId, profile);
        if (!verdict.isCreatable()) {
            throw new DistroNotCreatableException(verdict);
        }
        return verdict;
    }

    public static DistroGateVerdict requireCreatable(
            String distroId, String version, KernelProfile profile)
            throws DistroNotCreatableException {
        DistroGateVerdict verdict = evaluate(distroId, version, profile);
        if (!verdict.isCreatable()) {
            throw new DistroNotCreatableException(verdict);
        }
        return verdict;
    }

    /** For the assembler, after the caller authorizes the build and device. */
    public static DistroGateVerdict requireProvisionable(
            String distroId, KernelProfile profile, boolean candidateValidationAllowed)
            throws DistroNotCreatableException {
        DistroGateVerdict verdict = evaluate(distroId, profile);
        if (!verdict.canRunInQa(candidateValidationAllowed)) {
            throw new DistroNotCreatableException(verdict);
        }
        return verdict;
    }

    public static DistroGateVerdict requireProvisionable(
            String distroId,
            String version,
            KernelProfile profile,
            boolean candidateValidationAllowed)
            throws DistroNotCreatableException {
        DistroGateVerdict verdict = evaluate(distroId, version, profile);
        if (!verdict.canRunInQa(candidateValidationAllowed)) {
            throw new DistroNotCreatableException(verdict);
        }
        return verdict;
    }

    /**
     * Separate versioned QA candidates that must not overwrite legacy entries in
     * {@link #listKnownForProfile(KernelProfile)}.
     */
    public static List<DistroGateVerdict> listQaVersionCandidatesForProfile(KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        if (profile == KernelProfile.FULL_SMP_ARM64) {
            return List.of(VOID_FULL);
        }
        return List.of();
    }

    public static List<DistroGateVerdict> listKnownForProfile(KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        Map<String, DistroGateVerdict> verdicts =
                profile == KernelProfile.FULL_SMP_ARM64 ? FULL_SMP_VERDICTS : FAST_UP_VERDICTS;
        return List.of(
                verdicts.get("alpine"),
                verdicts.get("debian"),
                verdicts.get("ubuntu"),
                verdicts.get("arch"),
                verdicts.get("almalinux"),
                verdicts.get("rocky"),
                verdicts.get("fedora"),
                verdicts.get("opensuse"));
    }

    private record DistroRuntimeSpec(
            UmlDistroRuntimeProfile.ArchiveFormat archiveFormat,
            String nativeInitPath,
            boolean usesNativeSystemdInit,
            boolean requiresGuestAgent,
            int provisionMemMb,
            long provisionTimeoutMs) {}

    private static final DistroRuntimeSpec DEFAULT_RUNTIME_SPEC = new DistroRuntimeSpec(
            UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
            null,
            false,
            false,
            UmlLaunchSpec.DEFAULT_MEMORY_MB,
            UmlInstanceRootfsProvisioner.DEFAULT_PROVISION_TIMEOUT_MS);

    private static final Map<String, DistroRuntimeSpec> DISTRO_RUNTIME_SPECS = Map.of(
            "void",
            new DistroRuntimeSpec(UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ,
                    "/sbin/init", false, true, 768, UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS),
            "alpine",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    null,
                    false,
                    false,
                    UmlLaunchSpec.DEFAULT_MEMORY_MB,
                    UmlInstanceRootfsProvisioner.DEFAULT_PROVISION_TIMEOUT_MS),
            "debian",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_XZ,
                    "/sbin/init",
                    true,
                    true,
                    768,
                    UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS),
            "ubuntu",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    768,
                    UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS),
            "arch",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    768,
                    UmlInstanceRootfsProvisioner.DEFAULT_ARCH_PROVISION_TIMEOUT_MS),
            "almalinux",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    768,
                    UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS),
            "rocky",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    768,
                    UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS),
            // The Fedora 45 seed expands to 459,032,054 payload bytes (vs 239,973,172 for Rocky),
            // so the guest needs a full 1024 MB of page cache for the two streaming tar passes and
            // the dnf5/RPM database; 768 MB leaves too little headroom for the extractor closure.
            "fedora",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    1024,
                    UmlInstanceRootfsProvisioner.DEFAULT_FEDORA_PROVISION_TIMEOUT_MS),
            "opensuse",
            new DistroRuntimeSpec(
                    UmlDistroRuntimeProfile.ArchiveFormat.TAR_GZ,
                    "/sbin/init",
                    true,
                    true,
                    1024,
                    UmlInstanceRootfsProvisioner.DEFAULT_RPM_PROVISION_TIMEOUT_MS));

    /**
     * Resolves the converged runtime profile (rootfs archive format, native init path, provisioning
     * budget, and QA channel boundary) for a distribution and kernel profile pair.
     */
    public static UmlDistroRuntimeProfile resolveRuntimeProfile(
            String distroId, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return buildRuntimeProfile(evaluate(distroId, profile), profile);
    }

    public static UmlDistroRuntimeProfile resolveRuntimeProfile(
            String distroId, String version, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        return buildRuntimeProfile(evaluate(distroId, version, profile), profile);
    }

    private static UmlDistroRuntimeProfile buildRuntimeProfile(
            DistroGateVerdict verdict, KernelProfile profile) {
        String id = verdict.distroId();
        boolean isUbuntu2604 = OfficialUbuntuCatalog.isUbuntu2604(id, verdict.version());
        DistroRuntimeSpec spec = isUbuntu2604
                ? UBUNTU_2604_RUNTIME_SPEC
                : DISTRO_RUNTIME_SPECS.getOrDefault(id, DEFAULT_RUNTIME_SPEC);
        String defaultHostname = isUbuntu2604
                ? "qa-uml-ubuntu26"
                : "qa-uml-" + ("unknown".equals(id) ? "linux" : id);
        // Verified CREATABLE full-profile distros are admitted
        // on 4 KB public builds when full-smp-arm64 is bundled; QA_CANDIDATE and REFUSED distros
        // remain strictly restricted to isolated QA validation channels.
        boolean requiresIsolatedQa = profile == KernelProfile.FULL_SMP_ARM64 && !verdict.isCreatable();
        return new UmlDistroRuntimeProfile(
                id,
                verdict.version(),
                "aarch64",
                UmlKernelPayloadContract.descriptorFor(profile),
                verdict,
                spec.archiveFormat(),
                spec.nativeInitPath(),
                spec.usesNativeSystemdInit(),
                spec.requiresGuestAgent(),
                defaultHostname,
                spec.provisionMemMb(),
                spec.provisionTimeoutMs(),
                requiresIsolatedQa);
    }
}
