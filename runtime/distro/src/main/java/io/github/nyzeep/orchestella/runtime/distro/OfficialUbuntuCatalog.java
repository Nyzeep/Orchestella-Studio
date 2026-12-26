package io.github.nyzeep.orchestella.runtime.distro;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Pinned official catalog entries for Ubuntu 24.04 LTS (Noble Numbat) and the isolated QA
 * Ubuntu 26.04.1 LTS (Resolute Raccoon) cloudimg rootfs.
 *
 * <p>Legacy {@link #ubuntu()} and {@link #ubuntuUmlFull()} stay pinned to 24.04 ({@code noble}).
 * Ubuntu 26.04.1 carries its own separate identity, upstream cloudimg {@code .tar.xz} digest,
 * and {@code resolute} codename, and uses a dated Canonical release with an optional local import.
 */
public final class OfficialUbuntuCatalog {
    public static final String UBUNTU_2404_VERSION = "24.04";
    public static final String UBUNTU_2404_CODENAME = "noble";
    public static final String UBUNTU_2204_CODENAME = "jammy";

    public static final String UBUNTU_2604_VERSION = "26.04.1";
    public static final String UBUNTU_2604_CODENAME = "resolute";
    public static final String UBUNTU_2604_ALIAS = "ubuntu-26.04";
    public static final String UBUNTU_2604_CLOUDIMG_URL =
            "https://cloud-images.ubuntu.com/releases/resolute/release-20261212/ubuntu-26.04-server-cloudimg-arm64-root.tar.xz";
    public static final String UBUNTU_2604_CLOUDIMG_FILE_NAME =
            "ubuntu-26.04-server-cloudimg-arm64-root.tar.xz";
    public static final String UBUNTU_2604_CLOUDIMG_SHA256 =
            "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335";
    public static final long UBUNTU_2604_CLOUDIMG_SIZE_BYTES = 241_502_076L;

    private static final Pattern VERSION_2404 = Pattern.compile("24\\.04(?:\\.[0-9]+)?");
    private static final Pattern VERSION_2204 = Pattern.compile("22\\.04(?:\\.[0-9]+)?");
    private static final Pattern VERSION_2604 = Pattern.compile("26\\.04(?:\\.[0-9]+)?");

    public enum SourceKind {
        RAW_CANONICAL_BASE,
        DERIVED_UML_TARBALL,
        RAW_UPSTREAM_CLOUDIMG
    }

    public record UbuntuReleaseIdentity(
            String distroId,
            String version,
            String codename,
            SourceKind sourceKind,
            String architecture,
            String kernelProfile,
            String archiveFormat,
            String rootfsFileName,
            String sha256,
            long sizeBytes,
            URI sourceUri,
            boolean requiresLocalQaImport) {
        public UbuntuReleaseIdentity {
            Objects.requireNonNull(distroId, "distroId");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(codename, "codename");
            Objects.requireNonNull(sourceKind, "sourceKind");
            Objects.requireNonNull(architecture, "architecture");
            Objects.requireNonNull(kernelProfile, "kernelProfile");
            Objects.requireNonNull(archiveFormat, "archiveFormat");
            Objects.requireNonNull(rootfsFileName, "rootfsFileName");
            Objects.requireNonNull(sha256, "sha256");
            Objects.requireNonNull(sourceUri, "sourceUri");
        }
    }

    private OfficialUbuntuCatalog() {}

    public static DistroManifest ubuntu() {
        return new DistroManifest(
                "ubuntu",
                UBUNTU_2404_VERSION,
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
                UBUNTU_2404_VERSION,
                "aarch64",
                "https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                "ubuntu-24.04.5-uml-arm64-rootfs.tar.gz",
                "73fc53a8659b8afddd6d7d095798ea69ec61b157def404fd518fbba4ff5fa6b7",
                50_108_016L);
    }

    /**
     * Pinned upstream Canonical Ubuntu 26.04.1 LTS (Resolute Raccoon) ARM64 cloudimg rootfs
     * tarball for isolated full-profile UML QA validation only.
     */
    public static DistroManifest ubuntu2604CloudImg() {
        return new DistroManifest(
                "ubuntu",
                UBUNTU_2604_VERSION,
                "aarch64",
                UBUNTU_2604_CLOUDIMG_URL,
                UBUNTU_2604_CLOUDIMG_FILE_NAME,
                UBUNTU_2604_CLOUDIMG_SHA256,
                UBUNTU_2604_CLOUDIMG_SIZE_BYTES);
    }

    public static UbuntuReleaseIdentity qemuBase2404Identity() {
        DistroManifest base = ubuntu();
        return new UbuntuReleaseIdentity(
                base.id(),
                base.version(),
                UBUNTU_2404_CODENAME,
                SourceKind.RAW_CANONICAL_BASE,
                base.architecture(),
                "qemu",
                "tar.gz",
                base.rootfsFileName(),
                base.sha256(),
                base.sizeBytes(),
                base.source(),
                false);
    }

    public static UbuntuReleaseIdentity umlFull2404Identity() {
        DistroManifest uml = ubuntuUmlFull();
        return new UbuntuReleaseIdentity(
                uml.id(),
                uml.version(),
                UBUNTU_2404_CODENAME,
                SourceKind.DERIVED_UML_TARBALL,
                uml.architecture(),
                "full-smp-arm64",
                "tar.gz",
                uml.rootfsFileName(),
                uml.sha256(),
                uml.sizeBytes(),
                uml.source(),
                false);
    }

    public static UbuntuReleaseIdentity umlQa2604Identity() {
        DistroManifest qa = ubuntu2604CloudImg();
        return new UbuntuReleaseIdentity(
                qa.id(),
                qa.version(),
                UBUNTU_2604_CODENAME,
                SourceKind.RAW_UPSTREAM_CLOUDIMG,
                qa.architecture(),
                "full-smp-arm64",
                "tar.xz",
                qa.rootfsFileName(),
                qa.sha256(),
                qa.sizeBytes(),
                qa.source(),
                false);
    }

    /**
     * Resolves an explicit Ubuntu version or codename. Legacy null/blank/"latest" stay pinned to
     * {@code noble} (24.04); unknown or contradictory values fail closed with
     * {@link IllegalArgumentException}.
     */
    public static String resolveCodename(String version) {
        if (version == null) {
            return UBUNTU_2404_CODENAME;
        }
        String normalized = version.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || "latest".equals(normalized)) {
            return UBUNTU_2404_CODENAME;
        }
        if (UBUNTU_2404_CODENAME.equals(normalized) || VERSION_2404.matcher(normalized).matches()) {
            return UBUNTU_2404_CODENAME;
        }
        if (UBUNTU_2204_CODENAME.equals(normalized) || VERSION_2204.matcher(normalized).matches()) {
            return UBUNTU_2204_CODENAME;
        }
        if (UBUNTU_2604_CODENAME.equals(normalized) || VERSION_2604.matcher(normalized).matches()) {
            return UBUNTU_2604_CODENAME;
        }
        throw new IllegalArgumentException("unsupported Ubuntu version/codename: " + version);
    }

    public static boolean isUbuntu2604Selector(String distroId) {
        if (distroId == null) {
            return false;
        }
        String normalized = distroId.trim().toLowerCase(Locale.ROOT);
        return UBUNTU_2604_ALIAS.equals(normalized) || "ubuntu-26.04.1".equals(normalized);
    }

    public static boolean isUbuntu2604(String distroId, String version) {
        if (isUbuntu2604Selector(distroId)) {
            return version == null
                    || version.isBlank()
                    || "latest".equalsIgnoreCase(version.trim())
                    || isUbuntu2604Version(version);
        }
        return distroId != null
                && "ubuntu".equalsIgnoreCase(distroId.trim())
                && isUbuntu2604Version(version);
    }

    public static boolean isUbuntu2604Version(String version) {
        if (version == null) {
            return false;
        }
        String normalized = version.trim().toLowerCase(Locale.ROOT);
        return UBUNTU_2604_CODENAME.equals(normalized) || "26.04".equals(normalized)
                || UBUNTU_2604_VERSION.equals(normalized);
    }

    public static boolean isLegacyUbuntu2404Version(String version) {
        if (version == null) {
            return true;
        }
        String normalized = version.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty()
                || "latest".equals(normalized)
                || UBUNTU_2404_CODENAME.equals(normalized)
                || VERSION_2404.matcher(normalized).matches();
    }
}
