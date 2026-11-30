package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.distro.OfficialArchCatalog;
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
                    true));

    public static PackageManagerSpec packageManagerSpecFor(String distroId) {
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
        return PACKAGE_MANAGER_SPECS.get(normalized);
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
            archVerdict(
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
                    "Arch Linux ARM requires CONFIG_SECURITY_LANDLOCK (pacman sandbox fails with ENOSYS on fast-profile), systemd cgroup/ns stack, and lacks /bin/busybox."));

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
            archVerdict(
                    KernelProfile.FULL_SMP_ARM64,
                    DistroProfileStatus.QA_CANDIDATE,
                    4096,
                    List.of(KernelRequirementGap.UNVERIFIED_ON_PROFILE),
                    "Arch Linux ARM is a signed 4 KB full-profile QA candidate pending default pacman sandbox, upgrade, and restore validation."));

    private static DistroGateVerdict archVerdict(
            KernelProfile profile,
            DistroProfileStatus status,
            int requiredHostPageSizeBytes,
            List<KernelRequirementGap> gaps,
            String summary) {
        DistroManifest arch = OfficialArchCatalog.arch();
        return new DistroGateVerdict(
                arch.id(), arch.version(), profile, status, arch.rootfsFileName(), arch.sha256(),
                arch.sizeBytes(), gaps, summary, arch.signedSnapshot(), requiredHostPageSizeBytes);
    }

    private UmlDistroCapabilityCatalog() {}

    public static DistroGateVerdict evaluate(String distroId, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        String normalized = distroId == null ? "" : distroId.trim().toLowerCase(Locale.ROOT);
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

    public static DistroGateVerdict requireCreatable(String distroId, KernelProfile profile)
            throws DistroNotCreatableException {
        DistroGateVerdict verdict = evaluate(distroId, profile);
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

    public static List<DistroGateVerdict> listKnownForProfile(KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        Map<String, DistroGateVerdict> verdicts =
                profile == KernelProfile.FULL_SMP_ARM64 ? FULL_SMP_VERDICTS : FAST_UP_VERDICTS;
        return List.of(
                verdicts.get("alpine"),
                verdicts.get("debian"),
                verdicts.get("ubuntu"),
                verdicts.get("arch"));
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
                    UmlInstanceRootfsProvisioner.DEFAULT_ARCH_PROVISION_TIMEOUT_MS));

    /**
     * Resolves the converged runtime profile (rootfs archive format, native init path, provisioning
     * budget, and QA channel boundary) for a distribution and kernel profile pair.
     */
    public static UmlDistroRuntimeProfile resolveRuntimeProfile(
            String distroId, KernelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        DistroGateVerdict verdict = evaluate(distroId, profile);
        String id = verdict.distroId();
        DistroRuntimeSpec spec = DISTRO_RUNTIME_SPECS.getOrDefault(id, DEFAULT_RUNTIME_SPEC);
        String defaultHostname = "qa-uml-" + ("unknown".equals(id) ? "linux" : id);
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
                profile == KernelProfile.FULL_SMP_ARM64);
    }
}
