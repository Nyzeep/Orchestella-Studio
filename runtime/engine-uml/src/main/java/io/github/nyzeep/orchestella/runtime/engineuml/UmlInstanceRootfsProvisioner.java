package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog;
import io.github.nyzeep.orchestella.runtime.distro.OfficialVoidCatalog;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Atomic per-instance ext4 {@code ubd0} root-volume provisioner for standalone UML (W3-02 / R-02).
 *
 * <p>Centralizes input validation (distro gate, path hygiene, tar size/digest, optional hostfs
 * seed attestation), host space preflight, same-directory {@code .part} sparse image allocation,
 * isolated guest {@code mkfs.ext4} + {@code tar -xzpf} assembly under {@link UmlRuntimeSupervisor},
 * post-exit superblock verification, and write-locked atomic publication. An existing volume
 * can also refresh its managed shell files under the same exclusive root reservation.
 */
public final class UmlInstanceRootfsProvisioner {
    public static final String REASON_DISTRO_REFUSED = "uml-provision-distro-refused";
    public static final String REASON_INVALID_PATH = "uml-provision-invalid-path";
    public static final String REASON_PARTIAL_INPUT = "uml-provision-partial-input";
    public static final String REASON_CHECKSUM_MISMATCH = "uml-provision-checksum-mismatch";
    public static final String REASON_SEED_UNVERIFIED = "uml-provision-seed-unverified";
    public static final String REASON_INSUFFICIENT_SPACE = "uml-provision-insufficient-space";
    public static final String REASON_VOLUME_FORMAT_CONFLICT = "uml-provision-volume-format-conflict";
    public static final String REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION =
            "uml-provision-existing-volume-requires-explicit-migration";
    public static final String REASON_STALE_GENERATION = "uml-provision-stale-generation";
    public static final String REASON_COMPONENT_IDENTITY = "uml-component-identity-mismatch";
    public static final String REASON_GUEST_FAILED = "uml-provision-guest-failed";
    public static final String REASON_GUEST_TIMEOUT = "uml-provision-guest-timeout";
    public static final String REASON_GUEST_STOP_UNCONFIRMED =
            "uml-provision-guest-stop-unconfirmed";
    public static final String REASON_CANCELLED = "uml-provision-cancelled";
    public static final String REASON_EXT4_VERIFICATION_FAILED =
            "uml-provision-ext4-verification-failed";
    public static final String REASON_UNSUPPORTED_ARCHIVE_FORMAT =
            "uml-provision-unsupported-archive-format";
    public static final String REASON_ARCH_MIRROR_OVERRIDE = "uml-provision-arch-mirror-override";
    public static final String REASON_ARCH_SUDO_UNAVAILABLE = "uml-provision-arch-sudo-unavailable";
    public static final String REASON_APT_SUITE_MISMATCH = "uml-provision-apt-suite-mismatch";

    public static final long DEFAULT_PROVISION_TIMEOUT_MS = 120_000L;
    public static final long DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS = 600_000L;
    /** Ubuntu 26.04.1 cloudimg carries 54,747 entries (~1.24 GiB unpacked blocks) over xz. */
    public static final long DEFAULT_UBUNTU_2604_PROVISION_TIMEOUT_MS = 1_200_000L;
    public static final long VOID_MIN_ROOT_VOLUME_BYTES = 4L * 1024L * 1024L * 1024L;
    public static final long UBUNTU_2604_MIN_ROOT_VOLUME_BYTES = 4L * 1024L * 1024L * 1024L;
    // Bounds the measured 1,296,531,456 unpacked 4 KiB block bytes across 54,747 cloudimg entries.
    private static final long UBUNTU_2604_ARCHIVE_DATA_BLOCK_BYTES = 1_408L * 1024L * 1024L;
    private static final long UBUNTU_2604_MIN_EXT4_HEADROOM_BYTES = 256L * 1024L * 1024L;
    private static final long UBUNTU_2604_UPGRADE_HEADROOM_BYTES = 1_024L * 1024L * 1024L;
    // Measured usr/lib/aarch64-linux-gnu payload in Ubuntu 26.04.1 cloudimg is 253.1 MiB,
    // exceeding the default 192m stage-1 tmpfs budget.
    private static final String UBUNTU_2604_STAGE1_TMPFS_SIZE = "512m";
    private static final Pattern UBUNTU_NOBLE_OR_JAMMY_SUITE =
            Pattern.compile("(?i)\\b(noble|jammy)(-[a-z]+)?\\b");
    private static final Pattern UBUNTU_RESOLUTE_OR_JAMMY_SUITE =
            Pattern.compile("(?i)\\b(resolute|jammy)(-[a-z]+)?\\b");
    private static final Pattern DEB822_SIGNED_BY_LINE =
            Pattern.compile("(?im)^Signed-By:\\s+\\S+");
    /** Arch assembles a 49k-entry libarchive rootfs and then an upgrade-capable ext4 tree. */
    public static final long DEFAULT_ARCH_PROVISION_TIMEOUT_MS = 1_500_000L;
    /** RPM-family assembly streams a glibc userspace and then verifies DNF/account policy. */
    public static final long DEFAULT_RPM_PROVISION_TIMEOUT_MS = 900_000L;
    /**
     * Fedora 45 streams 499,473,408 tar payload bytes over 23,915 entries, roughly twice the
     * Rocky 9.9 seed, twice per provisioning run; the RPM timeout does not cover that on eMMC.
     */
    public static final long DEFAULT_FEDORA_PROVISION_TIMEOUT_MS = 1_200_000L;
    public static final long DEFAULT_STAGING_HEADROOM_BYTES = 16L * 1024L * 1024L;
    public static final long ARCH_MIN_ROOT_VOLUME_BYTES = 8L * 1024L * 1024L * 1024L;
    public static final long ARCH_DEFAULT_ROOT_VOLUME_BYTES = 12L * 1024L * 1024L * 1024L;
    /** RPM-family root volumes keep room for one full signed DNF upgrade. */
    public static final long RPM_MIN_ROOT_VOLUME_BYTES = 8L * 1024L * 1024L * 1024L;
    public static final long RPM_DEFAULT_ROOT_VOLUME_BYTES = 12L * 1024L * 1024L * 1024L;
    private static final long RPM_UPGRADE_HEADROOM_BYTES = 4L * 1024L * 1024L * 1024L;
    // Bounds Rocky's 239,973,172 payload bytes and 10,519 entries rounded to 4 KiB each.
    private static final long RPM_ARCHIVE_DATA_BLOCK_BYTES = 280L * 1024L * 1024L;
    // Fedora 45 streams 499,473,408 tar payload bytes and 23,915 entries; the same
    // payload-plus-4-KiB-per-entry rule rounded up to a 600 MiB block budget.
    private static final long FEDORA_ARCHIVE_DATA_BLOCK_BYTES = 600L * 1024L * 1024L;
    // openSUSE Leap 16.1 streams 164,156,416 tar payload bytes (152,212,900 file payload bytes)
    // across 7,181 entries; 192 MiB conservatively covers unpacked payload + 4 KiB block rounding.
    private static final long OPENSUSE_ARCHIVE_DATA_BLOCK_BYTES = 192L * 1024L * 1024L;
    private static final long RPM_MIN_EXT4_HEADROOM_BYTES = 512L * 1024L * 1024L;
    // 49,104 entries in the verified 2026-10 image, with regular payload rounded to 4 KiB.
    private static final long ARCH_ARCHIVE_DATA_BLOCK_BYTES = 2_193_645_568L;
    private static final long ARCH_MIN_EXT4_HEADROOM_BYTES = 512L * 1024L * 1024L;
    private static final long ARCH_UPGRADE_HEADROOM_BYTES = 4L * 1024L * 1024L * 1024L;
    private static final long CANCELLATION_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final String PROVISION_STEP_PREFIX = "ORCHESTELLA_PROVISION_STEP=";

    /** Guest-side context lines carried into the failure message (bounded, no secrets). */
    private static final String PROVISION_DETAIL_PREFIX = "ORC_PROV_DETAIL=";
    private static final String PROVISION_FAILURE_PREFIX = "ORCHESTELLA_UML_PROVISION_FAIL ";
    private static final String SHELL_REFRESH_OK_PREFIX = "ORCHESTELLA_UML_SHELL_REFRESH_OK ";
    private static final long SHELL_REFRESH_TIMEOUT_MS = 45_000L;
    private static final int PROVISION_MARKER_VERSION = 1;
    private static final int MAX_GUEST_OUTPUT_BYTES = 256 * 1024;
    private static final Pattern SAFE_HOST_SEGMENT = Pattern.compile("[A-Za-z0-9._-]{1,80}");
    private static final List<String> UNCONVERTED_DISK_IMAGE_SUFFIXES = List.of(
            ".raw.xz", ".raw.gz", ".raw",
            ".qcow2.xz", ".qcow2.gz", ".qcow2",
            ".iso", ".img", ".vmdk", ".vhd", ".vhdx");

    public enum ProvisionMode {
        CREATE_NEW,
        REPLACE_EXPLICIT
    }

    public enum ProvisionPhase {
        VERIFYING_SEED,
        CHECKING_STORAGE,
        STAGING_TOOLS,
        BOOTSTRAPPING_EXTRACTOR,
        EXTRACTING,
        SYNCING,
        PUBLISHED
    }

    @FunctionalInterface
    public interface ToolchainStager {
        void stageInto(Path stagingRoot) throws IOException;
    }

    @FunctionalInterface
    public interface GenerationGuard {
        boolean isCurrent(String instanceId, String generation);
    }

    @FunctionalInterface
    public interface PublishedCallback {
        void onPublished(ProvisionReceipt receipt) throws IOException;
    }

    public record SeedInput(
            String distroId,
            String distroVersion,
            Path verifiedTarPath,
            Path verifiedHostfsSeedDir,
            Path verifiedSidecarPath,
            String expectedSha256,
            long expectedSizeBytes) {
        public SeedInput {
            Objects.requireNonNull(distroId, "distroId");
            Objects.requireNonNull(distroVersion, "distroVersion");
            Objects.requireNonNull(verifiedTarPath, "verifiedTarPath");
            Objects.requireNonNull(expectedSha256, "expectedSha256");
            if (expectedSizeBytes <= 0L) {
                throw new IllegalArgumentException("expectedSizeBytes must be positive");
            }
        }
    }

    private static final Pattern SAFE_POSIX_USERNAME = Pattern.compile("^[a-z_][a-z0-9_-]{0,31}$");
    private static final Pattern SAFE_MIRROR_FILENAME = Pattern.compile("^[A-Za-z0-9._-]+$");
    private static final Pattern INSECURE_APT_DIRECTIVE = Pattern.compile(
            "(?i)(\\[\\s*trusted\\s*=\\s*yes\\s*]|allow-insecure|allowinsecurerepositories|allowdowngradetoinsecurerepositories|check-valid-until\\s*=\\s*false|trusted\\s*=\\s*yes)");
    private static final Pattern INSECURE_ALPINE_APK_DIRECTIVE = Pattern.compile(
            "(?i)(--allow-untrusted|\\ballow-untrusted\\b|--no-check-certificate)");

    /**
     * Optional guest provisioning payload (feature bundle, ordinary user, sudo grant, mirror file)
     * staged into native-systemd UML rootfs images (Debian now, Ubuntu in W02·05).
     */
    public record GuestProvisionSpec(
            GuestFeatureBundleExtractor.Bundle featureBundle,
            String defaultUser,
            String guestPassword,
            boolean hasSudo,
            String mirrorConfigFileName,
            byte[] mirrorConfigBytes) {
        public GuestProvisionSpec {
            if (defaultUser != null && defaultUser.isBlank()) {
                defaultUser = null;
            }
            if (defaultUser != null && !SAFE_POSIX_USERNAME.matcher(defaultUser).matches()) {
                throw new IllegalArgumentException("unsafe guest username: " + defaultUser);
            }
            if (guestPassword != null
                    && (guestPassword.indexOf('\0') >= 0
                            || guestPassword.indexOf('\r') >= 0
                            || guestPassword.indexOf('\n') >= 0)) {
                throw new IllegalArgumentException("guestPassword contains forbidden control characters");
            }
            if (mirrorConfigFileName != null && mirrorConfigFileName.isBlank()) {
                mirrorConfigFileName = null;
            }
            if (mirrorConfigFileName != null
                    && (!SAFE_MIRROR_FILENAME.matcher(mirrorConfigFileName).matches()
                            || ".".equals(mirrorConfigFileName)
                            || "..".equals(mirrorConfigFileName))) {
                throw new IllegalArgumentException("unsafe mirrorConfigFileName: " + mirrorConfigFileName);
            }
            if (mirrorConfigBytes != null) {
                if (mirrorConfigFileName == null) {
                    throw new IllegalArgumentException("mirrorConfigFileName required when mirrorConfigBytes set");
                }
                mirrorConfigBytes = mirrorConfigBytes.clone();
                for (byte b : mirrorConfigBytes) {
                    if (b == 0) {
                        throw new IllegalArgumentException("mirrorConfigBytes contains NUL byte");
                    }
                }
                String mirrorText = new String(mirrorConfigBytes, StandardCharsets.UTF_8);
                if (INSECURE_APT_DIRECTIVE.matcher(mirrorText).find()) {
                    throw new IllegalArgumentException("refusing insecure APT directive in mirror config");
                }
                if (INSECURE_ALPINE_APK_DIRECTIVE.matcher(mirrorText).find()) {
                    throw new IllegalArgumentException(
                            "refusing insecure Alpine apk directive in mirror config");
                }
            }
        }

        @Override
        public byte[] mirrorConfigBytes() {
            return mirrorConfigBytes == null ? null : mirrorConfigBytes.clone();
        }

        public boolean hasOrdinaryUser() {
            return defaultUser != null && !"root".equals(defaultUser);
        }

        public boolean hasMirrorConfig() {
            return mirrorConfigFileName != null && mirrorConfigBytes != null;
        }
    }

    public record ProvisionRequest(
            String instanceId,
            String generation,
            Path targetRootVolume,
            long capacityBytes,
            String hostname,
            SeedInput seedInput,
            ProvisionMode mode,
            String migrationReason,
            String kernelPath,
            String stubExePath,
            Path runtimeDir,
            Object instanceWriteLock,
            GenerationGuard generationGuard,
            PublishedCallback publishedCallback,
            long guestTimeoutMs,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs,
            UmlDistroCapabilityCatalog.KernelProfile kernelProfile,
            GuestProvisionSpec guestProvisionSpec,
            /* Set only by the launcher that already admitted this build and device. */
            boolean candidateValidationAllowed) {
        public ProvisionRequest(
                String instanceId,
                String generation,
                Path targetRootVolume,
                long capacityBytes,
                String hostname,
                SeedInput seedInput,
                ProvisionMode mode,
                String migrationReason,
                String kernelPath,
                String stubExePath,
                Path runtimeDir,
                Object instanceWriteLock,
                GenerationGuard generationGuard,
                PublishedCallback publishedCallback,
                long guestTimeoutMs,
                long stopGraceMs,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                UmlDistroCapabilityCatalog.KernelProfile kernelProfile,
                GuestProvisionSpec guestProvisionSpec) {
            this(
                    instanceId,
                    generation,
                    targetRootVolume,
                    capacityBytes,
                    hostname,
                    seedInput,
                    mode,
                    migrationReason,
                    kernelPath,
                    stubExePath,
                    runtimeDir,
                    instanceWriteLock,
                    generationGuard,
                    publishedCallback,
                    guestTimeoutMs,
                    stopGraceMs,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    kernelProfile,
                    guestProvisionSpec,
                    false);
        }

        public ProvisionRequest(
                String instanceId,
                String generation,
                Path targetRootVolume,
                long capacityBytes,
                String hostname,
                SeedInput seedInput,
                ProvisionMode mode,
                String migrationReason,
                String kernelPath,
                String stubExePath,
                Path runtimeDir,
                Object instanceWriteLock,
                GenerationGuard generationGuard,
                PublishedCallback publishedCallback,
                long guestTimeoutMs,
                long stopGraceMs,
                long forceWaitMs,
                long channelsCloseTimeoutMs) {
            this(
                    instanceId,
                    generation,
                    targetRootVolume,
                    capacityBytes,
                    hostname,
                    seedInput,
                    mode,
                    migrationReason,
                    kernelPath,
                    stubExePath,
                    runtimeDir,
                    instanceWriteLock,
                    generationGuard,
                    publishedCallback,
                    guestTimeoutMs,
                    stopGraceMs,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                    null,
                    false);
        }

        public ProvisionRequest(
                String instanceId,
                String generation,
                Path targetRootVolume,
                long capacityBytes,
                String hostname,
                SeedInput seedInput,
                ProvisionMode mode,
                String migrationReason,
                String kernelPath,
                String stubExePath,
                Path runtimeDir,
                Object instanceWriteLock,
                GenerationGuard generationGuard,
                PublishedCallback publishedCallback,
                long guestTimeoutMs,
                long stopGraceMs,
                long forceWaitMs,
                long channelsCloseTimeoutMs,
                UmlDistroCapabilityCatalog.KernelProfile kernelProfile) {
            this(
                    instanceId,
                    generation,
                    targetRootVolume,
                    capacityBytes,
                    hostname,
                    seedInput,
                    mode,
                    migrationReason,
                    kernelPath,
                    stubExePath,
                    runtimeDir,
                    instanceWriteLock,
                    generationGuard,
                    publishedCallback,
                    guestTimeoutMs,
                    stopGraceMs,
                    forceWaitMs,
                    channelsCloseTimeoutMs,
                    kernelProfile,
                    null,
                    false);
        }

        public ProvisionRequest {
            if (instanceId == null || instanceId.isBlank()) {
                throw new IllegalArgumentException("instanceId must not be blank");
            }
            if (generation == null || generation.isBlank()) {
                throw new IllegalArgumentException("generation must not be blank");
            }
            Objects.requireNonNull(targetRootVolume, "targetRootVolume");
            Objects.requireNonNull(seedInput, "seedInput");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(kernelPath, "kernelPath");
            Objects.requireNonNull(stubExePath, "stubExePath");
            Objects.requireNonNull(runtimeDir, "runtimeDir");
            Objects.requireNonNull(instanceWriteLock, "instanceWriteLock");
            Objects.requireNonNull(generationGuard, "generationGuard");
            Objects.requireNonNull(kernelProfile, "kernelProfile");
            if (capacityBytes < StorageContract.MIN_ROOT_VOLUME_BYTES
                    || capacityBytes > StorageContract.MAX_ROOT_VOLUME_BYTES) {
                throw new IllegalArgumentException("capacityBytes out of bounds: " + capacityBytes);
            }
        }
    }

    public record ProvisionReceipt(
            Path rootVolume,
            String volumeId,
            String distroId,
            String distroVersion,
            String rootfsSha256,
            long capacityBytes,
            boolean replacedExisting,
            long provisionedAtMillis) {}

    public static final class ProvisionException extends IOException {
        private static final long serialVersionUID = 1L;
        private final String reason;

        public ProvisionException(String reason, String detail) {
            super(detail == null || detail.isEmpty() ? reason : reason + ": " + detail);
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        public ProvisionException(String reason, String detail, Throwable cause) {
            super(detail == null || detail.isEmpty() ? reason : reason + ": " + detail, cause);
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        public String reason() {
            return reason;
        }
    }

    private final UmlProcessFactory processFactory;
    private final UmlRootReservationRegistry reservationRegistry;
    private final ToolchainStager toolchainStager;
    private final StorageContract.StorageSpaceChecker spaceChecker;
    private final Clock clock;

    public UmlInstanceRootfsProvisioner(
            UmlProcessFactory processFactory,
            UmlRootReservationRegistry reservationRegistry,
            ToolchainStager toolchainStager,
            StorageContract.StorageSpaceChecker spaceChecker,
            Clock clock) {
        this.processFactory = Objects.requireNonNull(processFactory, "processFactory");
        this.reservationRegistry =
                Objects.requireNonNull(reservationRegistry, "reservationRegistry");
        this.toolchainStager = Objects.requireNonNull(toolchainStager, "toolchainStager");
        this.spaceChecker = Objects.requireNonNull(spaceChecker, "spaceChecker");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** Provisions a target root volume while acquiring and releasing an exclusive reservation. */
    public ProvisionReceipt provision(ProvisionRequest request) throws IOException {
        return provision(request, ignored -> {});
    }

    public ProvisionReceipt provision(
            ProvisionRequest request, Consumer<ProvisionPhase> progress) throws IOException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(progress, "progress");
        Path normalizedTarget = validateTargetPath(request.targetRootVolume());
        UmlRootReservationRegistry.Reservation reservation =
                reservationRegistry.acquire(
                        normalizedTarget, request.instanceId(), request.generation());
        boolean retainReservationOnUnconfirmedStop = false;
        try {
            return executeProvision(request, normalizedTarget, progress);
        } catch (ProvisionException failure) {
            if (REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason())) {
                retainReservationOnUnconfirmedStop = true;
            }
            throw failure;
        } finally {
            if (!retainReservationOnUnconfirmedStop) {
                reservationRegistry.release(reservation);
            }
        }
    }

    /**
     * Provisions a target root volume under an already-held reservation owned by the caller
     * (e.g., {@code UmlInstanceLauncher} holding one reservation across provisioning and initial boot).
     */
    public ProvisionReceipt provisionWithHeldReservation(
            ProvisionRequest request, UmlRootReservationRegistry.Reservation heldReservation)
            throws IOException {
        return provisionWithHeldReservation(request, heldReservation, ignored -> {});
    }

    /** Reports host and guest assembly phases. Guest phases can arrive on the console thread. */
    public ProvisionReceipt provisionWithHeldReservation(
            ProvisionRequest request,
            UmlRootReservationRegistry.Reservation heldReservation,
            Consumer<ProvisionPhase> progress)
            throws IOException {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(heldReservation, "heldReservation");
        Objects.requireNonNull(progress, "progress");
        Path normalizedTarget = validateTargetPath(request.targetRootVolume());
        if (!normalizedTarget.equals(heldReservation.normalizedPath())
                || heldReservation.isReleased()) {
            throw new IllegalArgumentException(
                    "heldReservation does not match active target volume: " + normalizedTarget);
        }
        return executeProvision(request, normalizedTarget, progress);
    }

    /**
     * Stage the current managed shell files before booting an ext4 root with no local receipt.
     * First provisioning already wrote the bundle, so it only needs the matching receipt.
     */
    public void prepareShellAssetsForBoot(
            UmlLaunchSpec boot,
            UmlBootPlan.BootMode bootMode,
            UmlDistroRuntimeProfile profile,
            UmlRootReservationRegistry.Reservation reservation,
            GenerationGuard generationGuard,
            long stopGraceMs,
            long forceWaitMs,
            long channelsCloseTimeoutMs)
            throws IOException {
        Path root = validateTargetPath(boot.ubd0Path());
        if (boot.rootMode() != UmlLaunchSpec.RootMode.EXT4_UBD
                || !root.equals(reservation.normalizedPath()) || reservation.isReleased()) {
            throw new IllegalArgumentException("shell refresh requires the active ext4 root reservation");
        }
        Path runtimeDir = boot.runtimeDir();
        Path receipt = runtimeDir.resolve("uml-shell-bundle.receipt");
        BasicFileAttributes rootAttributes = Files.readAttributes(
                root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String diskIdentity = Objects.toString(rootAttributes.fileKey(), rootAttributes.creationTime().toString());
        String receiptBody = root.getFileName() + "\n" + diskIdentity + "\n" + rootAttributes.size() + "\n"
                + profile.distroId() + "\n" + UmlShellAssetUpgrader.stampBody(profile);
        if (Files.isRegularFile(receipt, LinkOption.NOFOLLOW_LINKS)
                && receiptBody.equals(new String(Files.readAllBytes(receipt), StandardCharsets.UTF_8))) {
            return;
        }

        GuestGenerationCheck checkGeneration = () -> validateCurrentGeneration(
                reservation.instanceId(), reservation.generation(), generationGuard);
        checkGeneration.run();
        if (bootMode != UmlBootPlan.BootMode.FIRST_PROVISION) {
            Path stageDir = Files.createTempDirectory(runtimeDir, "uml-shell-refresh-");
            boolean stopUnconfirmed = false;
            try {
                applyModeBestEffort(stageDir, 0755);
                toolchainStager.stageInto(stageDir);
                UmlShellAssetUpgrader.stageGuestRefresh(
                        stageDir.resolve("guest-assets/shell-refresh"), profile);
                String marker = SHELL_REFRESH_OK_PREFIX + UUID.randomUUID() + " ";
                writeUtf8(stageDir.resolve("um-command.sh"), shellRefreshCommand(marker), 0755, true);
                UmlLaunchSpec refresh = UmlLaunchSpec.builder()
                        .kernelPath(boot.kernelPath())
                        .stubExePath(boot.stubExePath())
                        .memMb(Math.min(boot.memMb(), profile.provisionMemMb()))
                        .vcpus(boot.vcpus())
                        .smpKernel(boot.smpKernel())
                        .rootMode(UmlLaunchSpec.RootMode.HOSTFS)
                        .ephemeralRootDir(stageDir)
                        .ubd0Path(root)
                        .runtimeDir(runtimeDir)
                        .extraArgs(List.of("console=tty0"))
                        .build();
                checkGeneration.run();
                String console = runStagedGuest(
                        refresh, checkGeneration,
                        new GuestTiming(SHELL_REFRESH_TIMEOUT_MS, stopGraceMs, forceWaitMs, channelsCloseTimeoutMs),
                        ignored -> {},
                        output -> hasShellRefreshResult(output, marker, "UPDATED", "CURRENT",
                                "DISABLED", "USER_MODIFIED"));
                if (!hasShellRefreshResult(console, marker, "UPDATED", "CURRENT",
                        "DISABLED", "USER_MODIFIED")) {
                    checkGeneration.run();
                    return;
                }
            } catch (ProvisionException failure) {
                stopUnconfirmed = REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
                throw failure;
            } finally {
                if (!stopUnconfirmed) deleteQuietly(stageDir);
            }
        }

        checkGeneration.run();
        Path pending = Files.createTempFile(runtimeDir, "uml-shell-bundle-", ".part");
        try {
            Files.write(pending, receiptBody.getBytes(StandardCharsets.UTF_8));
            moveFileIntoPlace(pending, receipt);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    /** Caller holds the original reservation. Only the independent candidate may be writable. */
    UmlGuestComponentUpgrader.Inventory runComponentGuest(
            UmlLaunchSpec boot, Path disk, boolean writeCopy,
            UmlGuestComponentUpgrader.Components components,
            UmlRootReservationRegistry.Reservation reservation,
            GenerationGuard generationGuard) throws IOException {
        if (!reservation.normalizedPath().equals(validateTargetPath(boot.ubd0Path()))
                || !reservation.instanceId().equals(components.instanceId()) || reservation.isReleased()
                || (writeCopy ? Files.isSameFile(disk, reservation.normalizedPath())
                        : !disk.equals(reservation.normalizedPath()))
                || !disk.isAbsolute() || !disk.getRoot().relativize(disk).toString().matches("[^,:\\s]+")) {
            throw new IOException("invalid maintenance disk");
        }
        GuestGenerationCheck check = () -> validateCurrentGeneration(
                reservation.instanceId(), reservation.generation(), generationGuard);
        check.run();
        Path stage = Files.createTempDirectory(boot.runtimeDir(), "guest-components-");
        boolean retain = false;
        try {
            applyModeBestEffort(stage, 0755);
            toolchainStager.stageInto(stage);
            components.stage(stage, writeCopy);
            String tag = "ORC_COMPONENT_" + UUID.randomUUID() + " ";
            writeUtf8(stage.resolve("um-command.sh"),
                    UmlGuestComponentUpgrader.maintenanceCommand(writeCopy, tag), 0755, true);
            UmlLaunchSpec helper = UmlLaunchSpec.builder()
                    .kernelPath(boot.kernelPath()).stubExePath(boot.stubExePath())
                    .memMb(components.profile().provisionMemMb())
                    .vcpus(boot.vcpus()).smpKernel(boot.smpKernel())
                    .rootMode(UmlLaunchSpec.RootMode.HOSTFS).ephemeralRootDir(stage)
                    .runtimeDir(boot.runtimeDir())
                    // Raw disk, no COW header detection. The original is also read-only at UBD level.
                    .extraArgs(List.of("console=tty0", (writeCopy ? "ubd0d=" : "ubd0rd=") + disk))
                    .build();
            check.run();
            String console;
            try {
                console = runStagedGuest(helper, check,
                        new GuestTiming(90_000L, 1_000L, UmlRuntimeSupervisor.DEFAULT_FORCE_WAIT_MS,
                                UmlRuntimeSupervisor.DEFAULT_CHANNELS_CLOSE_TIMEOUT_MS),
                        ignored -> {}, output -> output.contains(tag + "DONE")
                                || output.contains(tag + "IDENTITY_MISMATCH"));
            } catch (ProvisionException supervised) {
                throw supervised;
            } catch (IOException | RuntimeException unsupervised) {
                // The native reaper can still receive a late child after an interrupted spawn.
                // Without confirmed exit retain the stage, disk, memory and instance leases.
                throw new ProvisionException(REASON_GUEST_STOP_UNCONFIRMED,
                        "component process exit unconfirmed", unsupervised);
            }
            check.run();
            if (console.contains(tag + "IDENTITY_MISMATCH")) {
                throw new ProvisionException(REASON_COMPONENT_IDENTITY, "unverified instance or source");
            }
            return components.read(console, tag);
        } catch (ProvisionException failure) {
            retain = REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
            throw failure;
        } finally {
            if (!retain) deleteQuietly(stage);
        }
    }

    private static boolean hasShellRefreshResult(String output, String marker, String... statuses) {
        List<String> accepted = List.of(statuses);
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.startsWith(marker) && accepted.contains(line.substring(marker.length()))) {
                return true;
            }
        }
        return false;
    }

    private static String shellRefreshCommand(String marker) {
        return String.format(Locale.ROOT, """
                #!/bin/busybox sh
                set -eu
                BB=/bin/busybox
                cleanup() {
                    rc=$?
                    "$BB" umount /mnt/target 2>/dev/null || :
                    "$BB" sync 2>/dev/null || :
                    "$BB" poweroff -f 2>/dev/null || :
                    exit "$rc"
                }
                trap cleanup EXIT
                "$BB" mkdir -p /dev /mnt/target
                [ -b /dev/ubda ] || "$BB" mknod -m 0660 /dev/ubda b 98 0
                "$BB" mount -t ext4 /dev/ubda /mnt/target
                result=$("$BB" sh /guest-assets/shell-refresh/refresh.sh /mnt/target /guest-assets/shell-refresh "$BB")
                case "$result" in
                    UPDATED|CURRENT|DISABLED|USER_MODIFIED) ;;
                    *) exit 1 ;;
                esac
                "$BB" sync
                "$BB" umount /mnt/target
                "$BB" sync
                "$BB" printf '%%s\\n' '%s'"$result"
                trap - EXIT
                "$BB" poweroff -f 2>/dev/null || :
                exit 0
                """, marker);
    }

    private ProvisionReceipt executeProvision(
            ProvisionRequest request,
            Path normalizedTarget,
            Consumer<ProvisionPhase> progress)
            throws IOException {
        reportProgress(progress, ProvisionPhase.VERIFYING_SEED);
        UmlDistroRuntimeProfile runtimeProfile = validateDistroAndSeed(request);

        UmlVolumeInspector.VolumeInspection existing =
                validateTargetEligibility(normalizedTarget, request.mode(), request.migrationReason());

        Path targetDir = normalizedTarget.getParent();
        if (targetDir == null) {
            throw new ProvisionException(REASON_INVALID_PATH, "target volume must have a parent dir");
        }
        reportProgress(progress, ProvisionPhase.CHECKING_STORAGE);
        long requiredHostBytes = requiredHostStorageBytes(request, runtimeProfile);
        Files.createDirectories(targetDir);
        StorageContract.StoragePreflight.checkCreationSpace(spaceChecker, targetDir, requiredHostBytes);
        validateCurrentGeneration(request);

        Path runtimeDir = request.runtimeDir().toAbsolutePath().normalize();
        Files.createDirectories(runtimeDir);
        Files.createDirectories(runtimeDir.resolve("tmp"));

        String safeGen = sanitizeSegment(request.generation());
        Path tempVolume =
                targetDir.resolve(normalizedTarget.getFileName() + ".provision-" + safeGen + ".part");
        Path stageDir = runtimeDir.resolve("uml-provision-stage-" + safeGen);
        String volumeId = UUID.randomUUID().toString();
        boolean keepTempForUnconfirmedStop = false;

        try {
            reportProgress(progress, ProvisionPhase.STAGING_TOOLS);
            deleteRecursively(tempVolume);
            deleteRecursively(stageDir);

            createSparseFile(tempVolume, request.capacityBytes());
            prepareProvisionStageDir(request, stageDir, volumeId);
            validateCurrentGeneration(request);

            runProvisionGuest(request, stageDir, tempVolume, volumeId, progress);

            UmlVolumeInspector.VolumeInspection built = UmlVolumeInspector.inspect(tempVolume);
            if (!built.isExt4Ready()) {
                throw new ProvisionException(
                        REASON_EXT4_VERIFICATION_FAILED,
                        "assembled volume failed ext4 verification (" + built.state() + "): " + built.detail());
            }

            synchronized (request.instanceWriteLock()) {
                validateCurrentGeneration(request);
                UmlVolumeInspector.VolumeInspection currentTarget =
                        validateTargetEligibility(
                                normalizedTarget, request.mode(), request.migrationReason());
                boolean replacedExisting = currentTarget.isExt4Ready();

                Path backupVolume = null;
                boolean swapped = false;
                try {
                    if (Files.isRegularFile(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
                        backupVolume = targetDir.resolve(
                                normalizedTarget.getFileName() + ".backup-" + safeGen + ".part");
                        deleteRecursively(backupVolume);
                        moveFileIntoPlace(normalizedTarget, backupVolume);
                    }
                    moveFileIntoPlace(tempVolume, normalizedTarget);
                    swapped = true;

                    ProvisionReceipt receipt = new ProvisionReceipt(
                            normalizedTarget,
                            volumeId,
                            request.seedInput().distroId().trim().toLowerCase(Locale.ROOT),
                            request.seedInput().distroVersion(),
                            request.seedInput().expectedSha256().toLowerCase(Locale.ROOT),
                            request.capacityBytes(),
                            replacedExisting || existing.isExt4Ready(),
                            clock.millis());
                    if (request.publishedCallback() != null) {
                        request.publishedCallback().onPublished(receipt);
                    }
                    deleteQuietly(backupVolume);
                    backupVolume = null;
                    reportProgress(progress, ProvisionPhase.PUBLISHED);
                    return receipt;
                } catch (IOException | RuntimeException | Error publishFailure) {
                    if (swapped) {
                        try {
                            if (backupVolume != null
                                    && Files.isRegularFile(backupVolume, LinkOption.NOFOLLOW_LINKS)) {
                                moveFileIntoPlace(backupVolume, normalizedTarget);
                            } else {
                                Files.deleteIfExists(normalizedTarget);
                            }
                        } catch (IOException rollbackFailure) {
                            publishFailure.addSuppressed(rollbackFailure);
                        }
                    } else if (backupVolume != null
                            && Files.isRegularFile(backupVolume, LinkOption.NOFOLLOW_LINKS)
                            && !Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
                        try {
                            moveFileIntoPlace(backupVolume, normalizedTarget);
                        } catch (IOException rollbackFailure) {
                            publishFailure.addSuppressed(rollbackFailure);
                        }
                    }
                    throw publishFailure;
                } finally {
                    if (backupVolume != null
                            && Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
                        deleteQuietly(backupVolume);
                    }
                }
            }
        } catch (ProvisionException failure) {
            if (REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason())) {
                keepTempForUnconfirmedStop = true;
            }
            throw failure;
        } finally {
            if (!keepTempForUnconfirmedStop) {
                deleteQuietly(stageDir);
                deleteQuietly(tempVolume);
            }
        }
    }

    private static long requiredHostStorageBytes(
            ProvisionRequest request, UmlDistroRuntimeProfile runtimeProfile) throws ProvisionException {
        long sparseCapacityBytes = request.capacityBytes();
        if (isRpmFamily(runtimeProfile.distroId())) {
            // The RPM rootfs is streamed twice from the cached seed, so the host only needs the
            // sparse volume, the ext4 metadata and the reserve for one full signed DNF upgrade.
            long metadataBytes = Math.max(RPM_MIN_EXT4_HEADROOM_BYTES, sparseCapacityBytes / 32L);
            long dataBlockBytes = rpmArchiveDataBlockBytes(runtimeProfile.distroId());
            long upgradeReadyBytes =
                    dataBlockBytes + metadataBytes + RPM_UPGRADE_HEADROOM_BYTES;
            long minimumVolumeBytes = Math.max(RPM_MIN_ROOT_VOLUME_BYTES, upgradeReadyBytes);
            if (sparseCapacityBytes < minimumVolumeBytes) {
                throw new ProvisionException(
                        REASON_INSUFFICIENT_SPACE,
                        runtimeProfile.distroId() + " requires a guest disk of at least "
                                + minimumVolumeBytes + " bytes including "
                                + RPM_UPGRADE_HEADROOM_BYTES + " bytes for a signed upgrade");
            }
            return Math.addExact(upgradeReadyBytes, DEFAULT_STAGING_HEADROOM_BYTES);
        }
        if (isUbuntu2604(runtimeProfile)) {
            long metadataBytes =
                    Math.max(UBUNTU_2604_MIN_EXT4_HEADROOM_BYTES, sparseCapacityBytes / 32L);
            long upgradeReadyBytes =
                    UBUNTU_2604_ARCHIVE_DATA_BLOCK_BYTES
                            + metadataBytes
                            + UBUNTU_2604_UPGRADE_HEADROOM_BYTES;
            long minimumVolumeBytes = Math.max(UBUNTU_2604_MIN_ROOT_VOLUME_BYTES, upgradeReadyBytes);
            if (sparseCapacityBytes < minimumVolumeBytes) {
                throw new ProvisionException(
                        REASON_INSUFFICIENT_SPACE,
                        "Ubuntu 26.04.1 requires a guest disk of at least "
                                + minimumVolumeBytes + " bytes");
            }
            return Math.addExact(upgradeReadyBytes, DEFAULT_STAGING_HEADROOM_BYTES);
        }
        if ("void".equals(runtimeProfile.distroId()) && sparseCapacityBytes < VOID_MIN_ROOT_VOLUME_BYTES) {
            throw new ProvisionException(REASON_INSUFFICIENT_SPACE, "Void requires at least 4 GiB for XBPS");
        }
        if (!"arch".equals(runtimeProfile.distroId())) {
            return Math.addExact(sparseCapacityBytes, DEFAULT_STAGING_HEADROOM_BYTES);
        }
        // Budget for metadata, journal, ACLs and xattrs, plus free space for a full upgrade.
        // The verified gzip is already cached and mounted read-only; the provisioner makes no copy.
        long metadataBytes = Math.max(ARCH_MIN_EXT4_HEADROOM_BYTES, sparseCapacityBytes / 32L);
        long upgradeReadyBytes =
                ARCH_ARCHIVE_DATA_BLOCK_BYTES + metadataBytes + ARCH_UPGRADE_HEADROOM_BYTES;
        long minimumVolumeBytes = Math.max(ARCH_MIN_ROOT_VOLUME_BYTES, upgradeReadyBytes);
        if (sparseCapacityBytes < minimumVolumeBytes) {
            throw new ProvisionException(
                    REASON_INSUFFICIENT_SPACE,
                    "Arch requires a guest disk of at least " + minimumVolumeBytes
                            + " bytes including " + ARCH_UPGRADE_HEADROOM_BYTES + " bytes for upgrade");
        }
        return Math.addExact(upgradeReadyBytes, DEFAULT_STAGING_HEADROOM_BYTES);
    }

    private static boolean isUbuntu2604(UmlDistroRuntimeProfile profile) {
        return OfficialUbuntuCatalog.isUbuntu2604(profile.distroId(), profile.version());
    }

    private static boolean isUbuntu2404(UmlDistroRuntimeProfile profile) {
        return "ubuntu".equals(profile.distroId())
                && OfficialUbuntuCatalog.isLegacyUbuntu2404Version(profile.version());
    }

    /** Distributions whose userspace is an RPM database driven by DNF or Zypper. */
    private static boolean isRpmFamily(String distroId) {
        return "almalinux".equals(distroId)
                || "rocky".equals(distroId)
                || "fedora".equals(distroId)
                || "opensuse".equals(distroId);
    }

    /** Per-distro unpacked-payload budget across RPM-family seeds. */
    private static long rpmArchiveDataBlockBytes(String distroId) {
        return switch (distroId) {
            case "fedora" -> FEDORA_ARCHIVE_DATA_BLOCK_BYTES;
            case "opensuse" -> OPENSUSE_ARCHIVE_DATA_BLOCK_BYTES;
            default -> RPM_ARCHIVE_DATA_BLOCK_BYTES;
        };
    }

    private static boolean isUnconvertedDiskImage(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        for (String suffix : UNCONVERTED_DISK_IMAGE_SUFFIXES) {
            if (lower.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static Path validateTargetPath(Path rawTarget) throws ProvisionException {
        if (rawTarget == null) {
            throw new ProvisionException(REASON_INVALID_PATH, "targetRootVolume is null");
        }
        String rawText = rawTarget.toString();
        if (rawText.isBlank() || rawText.indexOf('\0') >= 0) {
            throw new ProvisionException(REASON_INVALID_PATH, "targetRootVolume contains blank or NUL");
        }
        for (Path segment : rawTarget) {
            if ("..".equals(segment.toString())) {
                throw new ProvisionException(REASON_INVALID_PATH, "targetRootVolume contains '..'");
            }
        }
        Path normalized = rawTarget.toAbsolutePath().normalize();
        Path fileName = normalized.getFileName();
        if (fileName == null || fileName.toString().endsWith(".part")) {
            throw new ProvisionException(
                    REASON_INVALID_PATH, "targetRootVolume must not target a .part staging file");
        }
        if (Files.isSymbolicLink(normalized)) {
            throw new ProvisionException(
                    REASON_INVALID_PATH, "targetRootVolume must not be a symbolic link");
        }
        if (normalized.getParent() != null && Files.isSymbolicLink(normalized.getParent())) {
            throw new ProvisionException(
                    REASON_INVALID_PATH, "targetRootVolume parent must not be a symbolic link");
        }
        return normalized;
    }

    private static UmlVolumeInspector.VolumeInspection validateTargetEligibility(
            Path target, ProvisionMode mode, String migrationReason) throws ProvisionException {
        UmlVolumeInspector.VolumeInspection inspection = UmlVolumeInspector.inspect(target);
        if (inspection.state() == UmlVolumeInspector.VolumeState.FORMAT_CONFLICT) {
            throw new ProvisionException(REASON_VOLUME_FORMAT_CONFLICT, inspection.detail());
        }
        if (mode == ProvisionMode.CREATE_NEW) {
            if (!inspection.isReadyToProvision()) {
                throw new ProvisionException(
                        REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION,
                        "existing volume (" + inspection.state() + ") requires explicit migration/replacement");
            }
        } else if (mode == ProvisionMode.REPLACE_EXPLICIT) {
            if (migrationReason == null || migrationReason.isBlank()) {
                throw new ProvisionException(
                        REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION,
                        "REPLACE_EXPLICIT requires a non-blank migrationReason");
            }
        }
        return inspection;
    }

    private static UmlDistroRuntimeProfile validateDistroAndSeed(ProvisionRequest request) throws IOException {
        SeedInput seed = request.seedInput();
        try {
            UmlDistroCapabilityCatalog.requireProvisionable(
                    seed.distroId(),
                    seed.distroVersion(),
                    request.kernelProfile(),
                    request.candidateValidationAllowed());
        } catch (UmlDistroCapabilityCatalog.DistroNotCreatableException refused) {
            throw new ProvisionException(REASON_DISTRO_REFUSED, refused.getMessage(), refused);
        }

        Path tarPath = seed.verifiedTarPath();
        if (tarPath.toString().indexOf('\0') >= 0 || containsParentDotSegment(tarPath)) {
            throw new ProvisionException(REASON_INVALID_PATH, "invalid seed tarball path");
        }
        Path normalizedTar = tarPath.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedTar)) {
            throw new ProvisionException(REASON_INVALID_PATH, "seed tarball must not be a symlink");
        }
        String tarName = normalizedTar.getFileName() != null ? normalizedTar.getFileName().toString() : "";
        if (tarName.endsWith(".part")) {
            throw new ProvisionException(
                    REASON_PARTIAL_INPUT, "refusing unverified .part download file: " + tarName);
        }
        UmlDistroRuntimeProfile runtimeProfile =
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        seed.distroId(), seed.distroVersion(), request.kernelProfile());
        String lowerTarName = tarName.toLowerCase(Locale.ROOT);
        if (isUbuntu2604(runtimeProfile)
                && (lowerTarName.contains("24.04")
                        || lowerTarName.contains("ubuntu-base-24.04")
                        || !(lowerTarName.endsWith(".tar.xz") || lowerTarName.endsWith(".txz")))) {
            throw new ProvisionException(
                    REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                    "Ubuntu 26.04.1 requires a .tar.xz cloudimg archive, got: " + tarName);
        }
        if (isUbuntu2404(runtimeProfile)
                && (lowerTarName.contains("26.04") || lowerTarName.contains("cloudimg"))) {
            throw new ProvisionException(
                    REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                    "Ubuntu 24.04 refuses Ubuntu 26.04/cloudimg seed archive: " + tarName);
        }
        GuestProvisionSpec guestSpec = request.guestProvisionSpec();
        if (!request.candidateValidationAllowed() &&
                UmlDistroCapabilityCatalog.versionedSeed(runtimeProfile.distroId(), runtimeProfile.version()) != null) {
            var pin = runtimeProfile.verdict();
            if (!pin.version().equals(seed.distroVersion()) || !tarName.equals(pin.expectedFileName())
                    || !pin.expectedSha256().equals(seed.expectedSha256())
                    || pin.expectedSizeBytes() != seed.expectedSizeBytes()) {
                throw new ProvisionException(REASON_SEED_UNVERIFIED,
                        "The archive identity does not match the pinned UML release");
            }
        }
        if ("void".equals(runtimeProfile.distroId())) {
            var pin = runtimeProfile.verdict();
            if (!tarName.equals(pin.expectedFileName()) || !pin.version().equals(seed.distroVersion())
                    || !pin.expectedSha256().equals(seed.expectedSha256())
                    || pin.expectedSizeBytes() != seed.expectedSizeBytes()
                    || (guestSpec != null && guestSpec.hasMirrorConfig())) {
                throw new ProvisionException(REASON_SEED_UNVERIFIED,
                        "Void requires the signed musl ROOTFS and its native XBPS configuration");
            }
        }
        if (guestSpec != null && guestSpec.hasMirrorConfig() && !isRpmFamily(runtimeProfile.distroId())
                && !"arch".equals(runtimeProfile.distroId())) {
            String nonCommentMirror = stripCommentLines(
                    new String(guestSpec.mirrorConfigBytes(), StandardCharsets.UTF_8));
            if (guestSpec.mirrorConfigFileName().endsWith(".sources")
                    && !DEB822_SIGNED_BY_LINE.matcher(nonCommentMirror).find()) {
                throw new ProvisionException(
                        REASON_APT_SUITE_MISMATCH,
                        "Deb822 .sources mirror config must declare Signed-By");
            }
            if (isUbuntu2604(runtimeProfile)
                    && UBUNTU_NOBLE_OR_JAMMY_SUITE.matcher(nonCommentMirror).find()) {
                throw new ProvisionException(
                        REASON_APT_SUITE_MISMATCH,
                        "refusing noble/jammy APT suite for Ubuntu 26.04.1 (resolute)");
            }
            if (isUbuntu2404(runtimeProfile)
                    && UBUNTU_RESOLUTE_OR_JAMMY_SUITE.matcher(nonCommentMirror).find()) {
                throw new ProvisionException(
                        REASON_APT_SUITE_MISMATCH,
                        "refusing resolute/jammy APT suite for Ubuntu 24.04 (noble)");
            }
        }
        if ("arch".equals(runtimeProfile.distroId()) && guestSpec != null) {
            if (guestSpec.hasMirrorConfig()) {
                throw new ProvisionException(
                        REASON_ARCH_MIRROR_OVERRIDE,
                        "Arch provisioning requires the signed snapshot's pacman configuration");
            }
            if (guestSpec.hasOrdinaryUser() && guestSpec.hasSudo()) {
                throw new ProvisionException(
                        REASON_ARCH_SUDO_UNAVAILABLE, "the signed Arch snapshot does not provide sudo");
            }
        }
        if (isUnconvertedDiskImage(tarName)) {
            throw new ProvisionException(
                    REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                    "unconverted disk image '" + tarName
                            + "' cannot be provisioned directly; convert to a verified .tar.gz/.tar.xz rootfs archive first");
        }
        if (!runtimeProfile.archiveFormat().matchesFileName(tarName)) {
            throw new ProvisionException(
                    REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                    "unsupported rootfs archive format: " + tarName);
        }
        if (!Files.isRegularFile(normalizedTar, LinkOption.NOFOLLOW_LINKS)) {
            throw new ProvisionException(
                    REASON_PARTIAL_INPUT, "verified rootfs tarball missing: " + normalizedTar);
        }
        long actualSize = Files.size(normalizedTar);
        if (actualSize != seed.expectedSizeBytes()) {
            throw new ProvisionException(
                    REASON_PARTIAL_INPUT,
                    "rootfs size mismatch: expected=" + seed.expectedSizeBytes() + ", actual=" + actualSize);
        }
        String actualSha = sha256Hex(normalizedTar, request);
        if (!MessageDigest.isEqual(
                seed.expectedSha256().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII),
                actualSha.getBytes(StandardCharsets.US_ASCII))) {
            throw new ProvisionException(
                    REASON_CHECKSUM_MISMATCH,
                    "rootfs digest mismatch: expected=" + seed.expectedSha256() + ", actual=" + actualSha);
        }

        if (seed.verifiedHostfsSeedDir() != null || seed.verifiedSidecarPath() != null) {
            if (seed.verifiedHostfsSeedDir() == null || seed.verifiedSidecarPath() == null) {
                throw new ProvisionException(
                        REASON_SEED_UNVERIFIED, "hostfs seed dir and sidecar must be paired");
            }
            Path seedDir = seed.verifiedHostfsSeedDir().toAbsolutePath().normalize();
            Path sidecar = seed.verifiedSidecarPath().toAbsolutePath().normalize();
            if (!Files.isDirectory(seedDir, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS)) {
                throw new ProvisionException(
                        REASON_SEED_UNVERIFIED, "hostfs seed dir or sidecar missing");
            }
            if (!attestsPin(sidecar, seed.expectedSha256().toLowerCase(Locale.ROOT))) {
                throw new ProvisionException(
                        REASON_SEED_UNVERIFIED, "hostfs seed sidecar pin mismatch");
            }
        }
        return runtimeProfile;
    }

    private static void validateCurrentGeneration(ProvisionRequest request)
            throws ProvisionException {
        validateCurrentGeneration(request.instanceId(), request.generation(), request.generationGuard());
    }

    private static void validateCurrentGeneration(String instanceId, String generation, GenerationGuard guard)
            throws ProvisionException {
        if (Thread.currentThread().isInterrupted()) {
            throw new ProvisionException(REASON_CANCELLED, "provisioning interrupted");
        }
        if (!guard.isCurrent(instanceId, generation)) {
            throw new ProvisionException(
                    REASON_STALE_GENERATION,
                    "stale provisioning generation: " + generation);
        }
    }

    /**
     * Stages the authoritative {@code guest-assets/shell} bundle under
     * {@code <stage>/etc/orchestella/shell} (W03-01). The provisioning guest copies this
     * directory verbatim into the new ext4 root, so a fresh instance and the QEMU guest share one
     * prompt, one LS_COLORS palette and one OSC 133 hook.
     */
    private static void stageShellBundle(Path etcOrch, UmlDistroRuntimeProfile runtimeProfile)
            throws IOException {
        Path shellDir = etcOrch.resolve("shell");
        Files.createDirectories(shellDir);
        applyModeBestEffort(shellDir, 0755);
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            writeUtf8(
                    shellDir.resolve(asset.fileName()),
                    asset.content(),
                    asset.modeOctal(),
                    false);
        }
        writeUtf8(
                shellDir.resolve(UmlGuestShellAssets.STAMP_FILE),
                UmlShellAssetUpgrader.stampBody(runtimeProfile),
                0644,
                false);
    }

    private void prepareProvisionStageDir(
            ProvisionRequest request, Path stageDir, String volumeId) throws IOException {
        Files.createDirectories(stageDir);
        applyModeBestEffort(stageDir, 0755);
        toolchainStager.stageInto(stageDir);
        UmlDistroRuntimeProfile runtimeProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                request.seedInput().distroId(), request.seedInput().distroVersion(), request.kernelProfile());
        String distroId = runtimeProfile.distroId();
        boolean arch = "arch".equals(distroId);
        boolean rpmFamily = isRpmFamily(distroId);
        if ("void".equals(distroId)) {
            // The shared initramfs predates runit and would force poweroff on an unknown PID 1.
            // Only replace the disposable provisioning copy, never the shared toolchain.
            Path agent = request.seedInput().verifiedTarPath().resolveSibling(OfficialVoidCatalog.AGENT);
            if (!Files.isRegularFile(agent, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(agent) != OfficialVoidCatalog.AGENT_SIZE) {
                throw new ProvisionException(REASON_SEED_UNVERIFIED, "Missing isolated runit guest agent");
            }
            Path staged = stageDir.resolve("opt/droidlayer/guest-agent");
            Files.copy(agent, staged, StandardCopyOption.REPLACE_EXISTING);
            if (!OfficialVoidCatalog.AGENT_SHA256.equals(sha256Hex(staged, request))) {
                throw new ProvisionException(REASON_CHECKSUM_MISMATCH, "Void runit agent digest mismatch");
            }
            applyModeBestEffort(staged, 0755);
        }
        List<String> requiredTools = runtimeProfile.requiresGuestAgent()
                ? List.of("sbin/mkfs.ext4", "etc/mke2fs.conf", "bin/busybox", "opt/droidlayer/guest-agent")
                : List.of("sbin/mkfs.ext4", "etc/mke2fs.conf", "bin/busybox");
        for (String required : requiredTools) {
            Path p = stageDir.resolve(required);
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                throw new ProvisionException(
                        REASON_SEED_UNVERIFIED, "missing staged provisioning tool: " + required);
            }
        }

        String hostname = sanitizeHostname(request.hostname());
        Path guestAssets = stageDir.resolve("guest-assets");
        Path etcOrch = guestAssets.resolve("etc/orchestella");
        Files.createDirectories(etcOrch);
        applyModeBestEffort(guestAssets, 0755);
        applyModeBestEffort(guestAssets.resolve("etc"), 0755);
        applyModeBestEffort(etcOrch, 0755);

        if (runtimeProfile.requiresGuestAgent()) {
            Path usrLibOrch = guestAssets.resolve("usr/lib/orchestella");
            Path profileD = guestAssets.resolve("etc/profile.d");
            Path systemdSystem = guestAssets.resolve("etc/systemd/system");
            Path systemdNetwork = guestAssets.resolve("etc/systemd/network");
            Files.createDirectories(usrLibOrch);
            Files.createDirectories(profileD);
            Files.createDirectories(systemdSystem);
            Files.createDirectories(systemdNetwork);
            for (Path dir : List.of(
                    guestAssets.resolve("usr"),
                    guestAssets.resolve("usr/lib"),
                    usrLibOrch,
                    profileD,
                    guestAssets.resolve("etc/systemd"),
                    systemdSystem,
                    systemdNetwork)) {
                applyModeBestEffort(dir, 0755);
            }
            writeUtf8(
                    etcOrch.resolve("forward-connection.sh"),
                    UmlPersistentGuestScripts.agentForwardConnectionScript(runtimeProfile),
                    0755,
                    true);
            // This runs only on new disks. Both console paths must use the same identity.
            var install = UmlDistroCapabilityCatalog.VersionedInstall.resolve(distroId, runtimeProfile.version());
            boolean loginAsUser = install != null && install.usesUserConsole(request.candidateValidationAllowed())
                    && request.guestProvisionSpec() != null && request.guestProvisionSpec().hasOrdinaryUser();
            if (loginAsUser) {
                writeUtf8(profileD.resolve("00-00-orchestella-user.sh"),
                        UmlPersistentGuestScripts.userPtyProfile(), 0644, false);
            }
            writeUtf8(
                    etcOrch.resolve("login-shell.sh"),
                    UmlPersistentGuestScripts.debianLoginShellScript(hostname, loginAsUser),
                    0755,
                    true);
            writeUtf8(
                    usrLibOrch.resolve("setup-creds.sh"),
                    UmlPersistentGuestScripts.debianCredsSetupScript(),
                    0755,
                    true);
            writeUtf8(
                    usrLibOrch.resolve("guest-agent-launcher.sh"),
                    UmlPersistentGuestScripts.debianGuestAgentLauncherScript(loginAsUser),
                    0755,
                    true);
            writeUtf8(
                    usrLibOrch.resolve("uml-network.sh"),
                    UmlPersistentGuestScripts.debianUmlNetworkScript(),
                    0755,
                    true);
            writeUtf8(
                    profileD.resolve("20-orchestella-terminal-integration.sh"),
                    UmlPersistentGuestScripts.debianTerminalIntegrationScript(),
                    0644,
                    false);
            writeUtf8(
                    profileD.resolve("00-orchestella-env.sh"),
                    UmlGuestShellAssets.profileEnvLoader(),
                    0644,
                    false);
            writeUtf8(
                    profileD.resolve("10-orchestella-graphics.sh"),
                    UmlGuestShellAssets.profileGraphicsLoader(),
                    0644,
                    false);
            stageShellBundle(etcOrch, runtimeProfile);
            writeUtf8(
                    systemdNetwork.resolve("10-orchestella-vec0.network"),
                    UmlPersistentGuestScripts.debianVec0NetworkdConfig(),
                    0644,
                    false);
            writeUtf8(
                    systemdSystem.resolve("orchestella-uml-creds.service"),
                    UmlPersistentGuestScripts.debianCredsUnit(),
                    0644,
                    false);
            writeUtf8(
                    systemdSystem.resolve("orchestella-guest-agent.service"),
                    UmlPersistentGuestScripts.debianGuestAgentUnit(),
                    0644,
                    false);
            writeUtf8(
                    systemdSystem.resolve("orchestella-uml-network.service"),
                    UmlPersistentGuestScripts.debianUmlNetworkUnit(runtimeProfile.distroId(), runtimeProfile.version()),
                    0644,
                    false);
            writeUtf8(
                    systemdSystem.resolve("orchestella-console.service"),
                    UmlPersistentGuestScripts.debianConsoleUnit(),
                    0644,
                    false);
            writeUtf8(
                    systemdSystem.resolve("orchestella-systemd-ready.service"),
                    UmlPersistentGuestScripts.nativeSystemdReadyUnit(),
                    0644,
                    false);
            Path provisionVarDir = guestAssets.resolve("var/lib/orchestella/provision");
            Files.createDirectories(provisionVarDir);
            writeUtf8(
                    provisionVarDir.resolve("state"),
                    "version=2\nstatus=ready\nruntime=uml\n",
                    0644,
                    false);
            GuestProvisionSpec guestSpec = request.guestProvisionSpec();
            if (arch || rpmFamily) {
                // Arch ships an empty /etc/machine-id and the RPM seeds an uninitialized one;
                // every instance gets its own 0444 id.
                writeUtf8(
                        guestAssets.resolve("etc/machine-id"),
                        UUID.randomUUID().toString().replace("-", "") + "\n",
                        0444,
                        false);
            }
            if (guestSpec != null && guestSpec.featureBundle() != null) {
                Path featuresStageDir = guestAssets.resolve("usr/local/lib/orchestella");
                Files.createDirectories(featuresStageDir);
                for (GuestFeatureBundleExtractor.ExtractedFile file : guestSpec.featureBundle().files()) {
                    writeRawBytes(
                            featuresStageDir.resolve(file.fileName()),
                            file.content(),
                            file.modeOctal(),
                            file.modeOctal() == 0755);
                }
                writeUtf8(
                        etcOrch.resolve("feature-bundle-version"),
                        "sha256=" + guestSpec.featureBundle().bundleSha256() + "\n",
                        0644,
                        false);
            }
            if (guestSpec != null && guestSpec.hasOrdinaryUser()) {
                writeUtf8(
                        etcOrch.resolve("instance-user"),
                        guestSpec.defaultUser() + "\n",
                        0600,
                        false);
            }
            if (hasProvisionPassword(guestSpec, arch)) {
                writeUtf8(
                        etcOrch.resolve(".provision-chpasswd"),
                        guestSpec.defaultUser() + ":" + guestSpec.guestPassword() + "\n",
                        0600,
                        false);
            }
            if (!arch && !rpmFamily && guestSpec != null && guestSpec.hasMirrorConfig()) {
                Path aptStageDir = guestAssets.resolve("etc/apt");
                Files.createDirectories(aptStageDir);
                writeRawBytes(
                        aptStageDir.resolve(guestSpec.mirrorConfigFileName()),
                        guestSpec.mirrorConfigBytes(),
                        0644,
                        false);
            }
        } else {
            writeUtf8(
                    guestAssets.resolve("um-command.sh"),
                    UmlPersistentGuestScripts.persistentUmCommandScript(),
                    0755,
                    true);
            writeUtf8(
                    etcOrch.resolve("bridge-agent.sh"),
                    UmlPersistentGuestScripts.persistentBridgeAgentScript(),
                    0755,
                    true);
            writeUtf8(
                    etcOrch.resolve("forward-connection.sh"),
                    UmlPersistentGuestScripts.forwardConnectionScript(),
                    0755,
                    true);
            writeUtf8(
                    etcOrch.resolve("login-shell.sh"),
                    UmlPersistentGuestScripts.persistentLoginShellScript(hostname),
                    0755,
                    true);
            writeUtf8(
                    etcOrch.resolve("ashrc"),
                    UmlPersistentGuestScripts.ashRcScript(),
                    0644,
                    false);
            stageShellBundle(etcOrch, runtimeProfile);
            GuestProvisionSpec alpineSpec = request.guestProvisionSpec();
            if (alpineSpec != null && alpineSpec.hasMirrorConfig()) {
                Path apkStageDir = guestAssets.resolve("etc/apk");
                Files.createDirectories(apkStageDir);
                writeRawBytes(
                        apkStageDir.resolve(alpineSpec.mirrorConfigFileName()),
                        alpineSpec.mirrorConfigBytes(),
                        0644,
                        false);
            }
        }
        writeUtf8(
                etcOrch.resolve("provision-marker"),
                formatProvisionMarker(request, volumeId),
                0644,
                false);
        writeUtf8(
                guestAssets.resolve("etc/hostname"),
                hostname + "\n",
                0644,
                false);

        Path seedTar = request.seedInput().verifiedTarPath().toAbsolutePath().normalize();
        String script = buildProvisionGuestScript(
                request.instanceId(),
                runtimeProfile,
                request.seedInput().expectedSha256().toLowerCase(Locale.ROOT),
                volumeId,
                seedTar.getParent(),
                seedTar.getFileName().toString(),
                request.guestProvisionSpec());
        writeUtf8(stageDir.resolve("um-command.sh"), script, 0755, true);
    }

    private void runProvisionGuest(
            ProvisionRequest request,
            Path stageDir,
            Path tempVolume,
            String volumeId,
            Consumer<ProvisionPhase> progress)
            throws IOException {
        UmlDistroRuntimeProfile runtimeProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                request.seedInput().distroId(), request.seedInput().distroVersion(), request.kernelProfile());
        int provisionMemMb = runtimeProfile.provisionMemMb();
        UmlLaunchSpec spec = UmlLaunchSpec.builder()
                .kernelPath(request.kernelPath())
                .stubExePath(request.stubExePath())
                .memMb(provisionMemMb)
                // W02·03 device evidence: the assembly boot intentionally keeps the
                // pre-W02·03 argv — no ncpus knob, so the full-smp payload brings up its
                // default (host-visible) CPU set and the assembly finishes inside the
                // 600 s budget (W01·05 measured 435-465 s on this shape; an explicit
                // ncpus=1 attempt timed out because single-CPU ext4 assembly is far
                // slower). The assembly boot is a staging tool, not the calibrated
                // instance launch: the instance path (UmlInstanceLauncher) is where the
                // requested/resolved vCPU chain is enforced and recorded.
                .rootMode(UmlLaunchSpec.RootMode.HOSTFS)
                .ephemeralRootDir(stageDir)
                .ubd0Path(tempVolume)
                .runtimeDir(request.runtimeDir())
                .extraArgs(List.of("console=tty0"))
                .build();

        long timeoutMs = request.guestTimeoutMs() > 0L
                ? request.guestTimeoutMs() : runtimeProfile.provisionTimeoutMs();
        String expectedToken = expectedSuccessLine(
                request.instanceId(),
                request.seedInput().distroId().trim().toLowerCase(Locale.ROOT),
                request.seedInput().expectedSha256().toLowerCase(Locale.ROOT),
                volumeId);
        runStagedGuest(spec, () -> validateCurrentGeneration(request),
                new GuestTiming(timeoutMs, request.stopGraceMs(), request.forceWaitMs(),
                        request.channelsCloseTimeoutMs()),
                progress, output -> output.contains(expectedToken));
    }

    private record GuestTiming(long timeoutMs, long stopGraceMs, long forceWaitMs, long channelsCloseTimeoutMs) {}

    @FunctionalInterface
    private interface GuestGenerationCheck {
        void run() throws ProvisionException;
    }

    private String runStagedGuest(
            UmlLaunchSpec spec,
            GuestGenerationCheck checkGeneration,
            GuestTiming timing,
            Consumer<ProvisionPhase> progress,
            Predicate<String> hasCompletion)
            throws IOException {
        UmlProcessHandle handle = processFactory.spawn(spec, 80, 24);
        // Never release caller/provision reservation inside the supervisor: we still need it
        // across ext4 inspection and atomic move; cleanup of reservation is owned by caller/finally.
        UmlRuntimeSupervisor supervisor = new UmlRuntimeSupervisor(
                handle,
                () -> closeQuietly(handle),
                () -> {},
                null,
                null,
                timing.forceWaitMs(),
                timing.channelsCloseTimeoutMs(),
                null);

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> drainStream(handle, captured, progress), "uml-provision-console");
        drain.setDaemon(true);
        drain.start();

        boolean timedOut;
        try {
            timedOut = !awaitProvisionExit(handle, checkGeneration, timing.timeoutMs());
        } catch (InterruptedException interrupted) {
            try {
                throw stopCancelledGuest(supervisor, timing.stopGraceMs(), new ProvisionException(
                        REASON_CANCELLED, "provisioning interrupted", interrupted));
            } finally {
                Thread.currentThread().interrupt();
            }
        } catch (ProvisionException cancelled) {
            // Clear a pending interrupt during the bounded stop. Restore it after reaping.
            boolean interrupted = Thread.interrupted();
            try {
                throw stopCancelledGuest(supervisor, timing.stopGraceMs(), cancelled);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        UmlRuntimeSupervisor.StopEvidence stopEvidence = supervisor.stop(timing.stopGraceMs());
        try {
            drain.join(1_000L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (stopEvidence.result() == UmlRuntimeSupervisor.StopResult.UNCONFIRMED) {
            throw new ProvisionException(
                    REASON_GUEST_STOP_UNCONFIRMED,
                    "provision guest failed to stop cleanly at stage=" + stopEvidence.stage()
                            + " pid=" + stopEvidence.pid());
        }
        String consoleLog = new String(captured.toByteArray(), StandardCharsets.UTF_8);
        if (timedOut) {
            throw new ProvisionException(
                    REASON_GUEST_TIMEOUT,
                    "provision guest timed out before finishing ext4 assembly (tail="
                            + provisionDiagnostic(consoleLog) + ")");
        }
        if (stopEvidence.exitCode() != 0 || !hasCompletion.test(consoleLog)) {
            throw new ProvisionException(
                    REASON_GUEST_FAILED,
                    "provision guest did not emit verified OK marker (exitCode="
                            + stopEvidence.exitCode() + "): " + provisionDiagnostic(consoleLog));
        }
        return consoleLog;
    }

    private static boolean awaitProvisionExit(
            UmlProcessHandle handle, GuestGenerationCheck checkGeneration, long timeoutMs)
            throws InterruptedException, ProvisionException {
        long start = System.nanoTime();
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (handle.isAlive()) {
            checkGeneration.run();
            long remaining = timeoutNanos - (System.nanoTime() - start);
            if (remaining <= 0L) {
                return !handle.isAlive();
            }
            if (handle.waitFor(Math.min(remaining, CANCELLATION_POLL_NANOS), TimeUnit.NANOSECONDS)) {
                break;
            }
        }
        return true;
    }

    private static ProvisionException stopCancelledGuest(
            UmlRuntimeSupervisor supervisor, long stopGraceMs, ProvisionException cancelled) {
        UmlRuntimeSupervisor.StopEvidence evidence = supervisor.stop(stopGraceMs);
        if (evidence.result() == UmlRuntimeSupervisor.StopResult.UNCONFIRMED) {
            return new ProvisionException(
                    REASON_GUEST_STOP_UNCONFIRMED,
                    "cancelled provision guest failed to stop at stage=" + evidence.stage()
                            + " pid=" + evidence.pid(),
                    cancelled);
        }
        return cancelled;
    }

    static String buildProvisionGuestScript(
            String instanceId,
            UmlDistroRuntimeProfile runtimeProfile,
            String rootfsSha256,
            String volumeId,
            Path tarParentDir,
            String tarFileName,
            GuestProvisionSpec guestSpec) {
        String okLine = expectedSuccessLine(instanceId, runtimeProfile.distroId(), rootfsSha256, volumeId);
        String safeParent = shellQuote(tarParentDir.toAbsolutePath().toString());
        String safeSeedTar = shellQuote("/mnt/seed/" + tarFileName);
        if (runtimeProfile.requiresGuestAgent()) {
            return buildNativeProvisionGuestScript(
                    okLine, safeParent, safeSeedTar, tarFileName, rootfsSha256, runtimeProfile, guestSpec);
        }
        return buildAlpineProvisionGuestScript(okLine, safeParent, safeSeedTar, guestSpec);
    }

    private static String buildAlpineProvisionGuestScript(
            String okLine, String safeParent, String safeSeedTar, GuestProvisionSpec guestSpec) {
        StringBuilder mirrorInjection = new StringBuilder();
        if (guestSpec != null && guestSpec.hasMirrorConfig()) {
            String safeMirrorName = shellQuote(guestSpec.mirrorConfigFileName());
            mirrorInjection
                    .append("\"$BB\" mkdir -p /mnt/target/etc/apk\n")
                    .append("\"$BB\" cp /guest-assets/etc/apk/")
                    .append(safeMirrorName)
                    .append(" /mnt/target/etc/apk/")
                    .append(safeMirrorName)
                    .append(" || fail_prov cp_apk_mirror $?\n")
                    .append("\"$BB\" chmod 0644 /mnt/target/etc/apk/")
                    .append(safeMirrorName)
                    .append("\n");
        }
        return buildProvisionPreamble(safeParent, "umask=0000", false, false)
                + "\"$BB\" tar -xzpf " + safeSeedTar + " -C /mnt/target || fail_prov untar $?\n"
                + "\"$BB\" umount /mnt/seed || :\n"
                + "\"$BB\" mkdir -p /mnt/target/etc/orchestella /mnt/target/tmp /mnt/target/run /mnt/target/root /mnt/target/proc /mnt/target/sys /mnt/target/dev /mnt/target/dev/pts /mnt/target/sys/fs/cgroup\n"
                + "\"$BB\" chmod 1777 /mnt/target/tmp 2>/dev/null || :\n"
                + "\"$BB\" cp /guest-assets/um-command.sh /mnt/target/um-command.sh || fail_prov cp_cmd $?\n"
                + "\"$BB\" chmod 0755 /mnt/target/um-command.sh || fail_prov chmod_cmd $?\n"
                + "\"$BB\" cp /guest-assets/etc/orchestella/bridge-agent.sh /mnt/target/etc/orchestella/bridge-agent.sh || fail_prov cp_agent $?\n"
                + "\"$BB\" chmod 0755 /mnt/target/etc/orchestella/bridge-agent.sh || fail_prov chmod_agent $?\n"
                + "\"$BB\" cp /guest-assets/etc/orchestella/forward-connection.sh /mnt/target/etc/orchestella/forward-connection.sh || fail_prov cp_forward $?\n"
                + "\"$BB\" chmod 0755 /mnt/target/etc/orchestella/forward-connection.sh || fail_prov chmod_forward $?\n"
                + "\"$BB\" cp /guest-assets/etc/orchestella/login-shell.sh /mnt/target/etc/orchestella/login-shell.sh || fail_prov cp_login $?\n"
                + "\"$BB\" chmod 0755 /mnt/target/etc/orchestella/login-shell.sh || fail_prov chmod_login $?\n"
                + "\"$BB\" cp /guest-assets/etc/orchestella/ashrc /mnt/target/etc/orchestella/ashrc || fail_prov cp_ashrc $?\n"
                + "\"$BB\" chmod 0644 /mnt/target/etc/orchestella/ashrc\n"
                + "\"$BB\" mkdir -p /mnt/target/etc/orchestella/shell || fail_prov mkdir_shell $?\n"
                + "for shell_asset in /guest-assets/etc/orchestella/shell/*; do\n"
                + "    [ -f \"$shell_asset\" ] || continue\n"
                + "    \"$BB\" cp \"$shell_asset\" \"/mnt/target/etc/orchestella/shell/${shell_asset##*/}\" || fail_prov cp_shell_asset $?\n"
                + "    \"$BB\" chmod 0644 \"/mnt/target/etc/orchestella/shell/${shell_asset##*/}\"\n"
                + "done\n"
                + "\"$BB\" cp /guest-assets/etc/orchestella/provision-marker /mnt/target/etc/orchestella/provision-marker || fail_prov cp_marker $?\n"
                + "\"$BB\" chmod 0644 /mnt/target/etc/orchestella/provision-marker\n"
                + "\"$BB\" cp /guest-assets/etc/hostname /mnt/target/etc/hostname || fail_prov cp_host $?\n"
                + "\"$BB\" chmod 0644 /mnt/target/etc/hostname\n"
                + mirrorInjection
                + "if [ -e /mnt/target/usr/bin/vi ] && [ ! -e /mnt/target/usr/bin/vim ]; then\n"
                + "    \"$BB\" ln -s vi /mnt/target/usr/bin/vim 2>/dev/null || :\n"
                + "fi\n"
                + "[ -x /mnt/target/bin/busybox ] || fail_prov verify_busybox 1\n"
                + "[ -x /mnt/target/um-command.sh ] || fail_prov verify_cmd 1\n"
                + buildProvisionFinish(okLine);
    }

    private static String buildNativeProvisionGuestScript(
            String okLine,
            String safeParent,
            String safeSeedTar,
            String tarFileName,
            String rootfsSha256,
            UmlDistroRuntimeProfile runtimeProfile,
            GuestProvisionSpec guestSpec) {
        boolean arch = "arch".equals(runtimeProfile.distroId());
        boolean rpmFamily = isRpmFamily(runtimeProfile.distroId());
        boolean runit = "void".equals(runtimeProfile.distroId());
        boolean ubuntu2604 = isUbuntu2604(runtimeProfile);
        boolean pinnedResolute = ubuntu2604
                && runtimeProfile.verdict().profile() == UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                && rootfsSha256.equals(runtimeProfile.verdict().expectedSha256());
        String lower = tarFileName.toLowerCase(Locale.ROOT);
        String decompCmd;
        if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
            decompCmd = "\"$BB\" xzcat " + safeSeedTar;
        } else if (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) {
            decompCmd = "\"$BB\" zcat " + safeSeedTar;
        } else if (lower.endsWith(".tar")) {
            decompCmd = "\"$BB\" cat " + safeSeedTar;
        } else {
            decompCmd = switch (runtimeProfile.archiveFormat()) {
                case TAR_XZ -> "\"$BB\" xzcat " + safeSeedTar;
                case TAR_GZ -> "\"$BB\" zcat " + safeSeedTar;
                case TAR -> "\"$BB\" cat " + safeSeedTar;
            };
        }
        StringBuilder sb = new StringBuilder();
        sb.append(buildProvisionPreamble(
                        safeParent,
                        "acl,user_xattr",
                        true,
                        arch || runit || ubuntu2604,
                        ubuntu2604 ? UBUNTU_2604_STAGE1_TMPFS_SIZE : "192m"))
                .append("stream_tar() {\n")
                .append("    rm -f /tmp/decomp.rc\n")
                .append("    ").append(decompCmd).append("\n")
                .append("    printf '%s\\n' \"$?\" > /tmp/decomp.rc\n")
                .append("}\n")
                .append("check_decomp() {\n")
                .append("    decomp_rc=1\n")
                .append("    if [ -r /tmp/decomp.rc ]; then\n")
                .append("        read -r decomp_rc </tmp/decomp.rc || decomp_rc=1\n")
                .append("    fi\n")
                .append("    [ \"${decomp_rc:-1}\" -eq 0 ] || fail_prov decomp \"${decomp_rc:-1}\"\n")
                .append("}\n")
                .append(runit ? voidTarExtraction() : arch ? archTarExtraction()
                        : rpmFamily ? rpmTarExtraction() : gnuTarExtraction())
                .append("\"$BB\" echo 'ORCHESTELLA_PROVISION_STEP=stage2_done'\n")
                .append("\"$BB\" rm -rf /tmp/gnutar /tmp/decomp.rc\n")
                .append(arch || runit || ubuntu2604
                        ? "\"$BB\" umount /mnt/seed || fail_prov unmount_seed $?\n"
                        : "\"$BB\" umount /mnt/seed || :\n")
                .append(pinnedResolute ? prepareResoluteHardware() : "")
                .append("\"$BB\" mkdir -p /mnt/target/etc/orchestella /mnt/target/usr/lib/orchestella ")
                .append("/mnt/target/usr/local/lib/orchestella /mnt/target/var/lib/orchestella/provision ")
                .append("/mnt/target/var/lib/orchestella/features ")
                .append(runit ? "" : "/mnt/target/etc/systemd/system/multi-user.target.wants /mnt/target/etc/systemd/network ")
                .append("/mnt/target/etc/profile.d /mnt/target/tmp /mnt/target/run /mnt/target/root ")
                .append("/mnt/target/proc /mnt/target/sys /mnt/target/dev /mnt/target/dev/pts /mnt/target/sys/fs/cgroup\n")
                .append("\"$BB\" chmod 1777 /mnt/target/tmp 2>/dev/null || :\n")
                .append("\"$BB\" chmod 0700 /mnt/target/var/lib/orchestella/features || fail_prov chmod_features_dir $?\n")
                .append("\"$BB\" cp /bin/busybox /mnt/target/usr/lib/orchestella/busybox || fail_prov cp_busybox $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/usr/lib/orchestella/busybox || fail_prov chmod_busybox $?\n")
                .append("\"$BB\" cp /opt/droidlayer/guest-agent /mnt/target/usr/bin/orchestella-guest-agent || fail_prov cp_agent $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/usr/bin/orchestella-guest-agent || fail_prov chmod_agent $?\n")
                .append("\"$BB\" cp /guest-assets/etc/orchestella/forward-connection.sh /mnt/target/etc/orchestella/forward-connection.sh || fail_prov cp_forward $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/etc/orchestella/forward-connection.sh || fail_prov chmod_forward $?\n")
                .append("\"$BB\" cp /guest-assets/etc/orchestella/login-shell.sh /mnt/target/etc/orchestella/login-shell.sh || fail_prov cp_login $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/etc/orchestella/login-shell.sh || fail_prov chmod_login $?\n")
                .append("\"$BB\" cp /guest-assets/usr/lib/orchestella/setup-creds.sh /mnt/target/usr/lib/orchestella/setup-creds.sh || fail_prov cp_creds $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/usr/lib/orchestella/setup-creds.sh || fail_prov chmod_creds $?\n")
                .append("\"$BB\" cp /guest-assets/usr/lib/orchestella/guest-agent-launcher.sh /mnt/target/usr/lib/orchestella/guest-agent-launcher.sh || fail_prov cp_agent_launch $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/usr/lib/orchestella/guest-agent-launcher.sh || fail_prov chmod_agent_launch $?\n")
                .append("\"$BB\" cp /guest-assets/usr/lib/orchestella/uml-network.sh /mnt/target/usr/lib/orchestella/uml-network.sh || fail_prov cp_net $?\n")
                .append("\"$BB\" chmod 0755 /mnt/target/usr/lib/orchestella/uml-network.sh || fail_prov chmod_net $?\n")
                .append("\"$BB\" cp /guest-assets/etc/profile.d/20-orchestella-terminal-integration.sh /mnt/target/etc/profile.d/20-orchestella-terminal-integration.sh || fail_prov cp_prof $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/profile.d/20-orchestella-terminal-integration.sh\n")
                .append("\"$BB\" cp /guest-assets/etc/profile.d/00-orchestella-env.sh /mnt/target/etc/profile.d/00-orchestella-env.sh || fail_prov cp_prof_env $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/profile.d/00-orchestella-env.sh\n")
                .append("\"$BB\" cp /guest-assets/etc/profile.d/10-orchestella-graphics.sh /mnt/target/etc/profile.d/10-orchestella-graphics.sh || fail_prov cp_prof_gfx $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/profile.d/10-orchestella-graphics.sh\n")
                .append("\"$BB\" mkdir -p /mnt/target/etc/orchestella/shell || fail_prov mkdir_shell $?\n")
                .append("for shell_asset in /guest-assets/etc/orchestella/shell/*; do\n")
                .append("    [ -f \"$shell_asset\" ] || continue\n")
                .append("    \"$BB\" cp \"$shell_asset\" \"/mnt/target/etc/orchestella/shell/${shell_asset##*/}\" || fail_prov cp_shell_asset $?\n")
                .append("    \"$BB\" chmod 0644 \"/mnt/target/etc/orchestella/shell/${shell_asset##*/}\"\n")
                .append("done\n");
        if (runit) {
            sb.append(prepareVoidGuest());
        } else {
            sb.append("\"$BB\" cp /guest-assets/etc/systemd/network/10-orchestella-vec0.network /mnt/target/etc/systemd/network/10-orchestella-vec0.network || fail_prov cp_netd $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/systemd/network/10-orchestella-vec0.network\n")
                .append("for unit in orchestella-uml-creds.service orchestella-guest-agent.service ")
                .append("orchestella-uml-network.service orchestella-console.service orchestella-systemd-ready.service; do\n")
                .append("    \"$BB\" cp \"/guest-assets/etc/systemd/system/$unit\" \"/mnt/target/etc/systemd/system/$unit\" || fail_prov cp_unit $?\n")
                .append("    \"$BB\" chmod 0644 \"/mnt/target/etc/systemd/system/$unit\"\n")
                .append("    \"$BB\" ln -sf \"../$unit\" \"/mnt/target/etc/systemd/system/multi-user.target.wants/$unit\" || fail_prov link_unit $?\n")
                .append("done\n")
                .append("for masked in console-getty.service serial-getty@ttyS0.service getty@tty1.service systemd-networkd-wait-online.service; do\n")
                .append("    \"$BB\" ln -sf /dev/null \"/mnt/target/etc/systemd/system/$masked\" || :\n")
                .append("done\n");
        }
        sb.append("\"$BB\" cp /guest-assets/var/lib/orchestella/provision/state /mnt/target/var/lib/orchestella/provision/state || fail_prov cp_prov_state $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/var/lib/orchestella/provision/state\n")
                .append("\"$BB\" cp /guest-assets/etc/orchestella/provision-marker /mnt/target/etc/orchestella/provision-marker || fail_prov cp_marker $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/orchestella/provision-marker\n")
                .append("\"$BB\" cp /guest-assets/etc/hostname /mnt/target/etc/hostname || fail_prov cp_host $?\n")
                .append("\"$BB\" chmod 0644 /mnt/target/etc/hostname\n");

        if (guestSpec != null && guestSpec.featureBundle() != null) {
            for (GuestFeatureBundleExtractor.ExtractedFile file : guestSpec.featureBundle().files()) {
                String safeName = file.fileName();
                String modeStr = String.format(Locale.ROOT, "%04o", file.modeOctal());
                sb.append("\"$BB\" cp /guest-assets/usr/local/lib/orchestella/").append(safeName)
                        .append(" /mnt/target/usr/local/lib/orchestella/").append(safeName)
                        .append(" || fail_prov cp_feature $?\n")
                        .append("\"$BB\" chmod ").append(modeStr)
                        .append(" /mnt/target/usr/local/lib/orchestella/").append(safeName)
                        .append(" || fail_prov chmod_feature $?\n");
            }
            sb.append("\"$BB\" cp /guest-assets/etc/orchestella/feature-bundle-version /mnt/target/etc/orchestella/feature-bundle-version || fail_prov cp_bundle_ver $?\n")
                    .append("\"$BB\" chmod 0644 /mnt/target/etc/orchestella/feature-bundle-version\n")
                    .append("[ -x /mnt/target/usr/local/lib/orchestella/profilectl ] || fail_prov verify_profilectl 1\n")
                    .append("[ -f /mnt/target/usr/local/lib/orchestella/inputs.json ] || fail_prov verify_inputs_json 1\n");
        }
        if (arch) {
            sb.append(prepareArchGuest());
        }
        if (rpmFamily) {
            sb.append(prepareRpmGuest(runtimeProfile.distroId()));
        }
        String accountTools = arch || runit ? "/usr/bin/" : "/usr/sbin/";
        if (guestSpec != null && guestSpec.hasOrdinaryUser()) {
            String user = guestSpec.defaultUser();
            String safeUser = shellQuote(user);
            if (arch || runit || ubuntu2604 || "fedora".equals(runtimeProfile.distroId())) {
                sb.append("if \"$BB\" chroot /mnt/target /usr/bin/id -u ")
                        .append(safeUser).append(" >/dev/null 2>&1; then\n")
                        .append("    fail_prov account_conflict 1\n")
                        .append("fi\n");
            }
            sb.append("if ! \"$BB\" chroot /mnt/target /bin/sh -c 'id -u ")
                    .append(user).append(" >/dev/null 2>&1'; then\n")
                    .append("    \"$BB\" chroot /mnt/target ").append(accountTools)
                    .append("useradd -m -s /bin/bash ")
                    .append(safeUser).append(" || fail_prov useradd $?\n")
                    .append("elif [ ! -d /mnt/target/home/").append(user).append(" ]; then\n")
                    .append("    \"$BB\" chroot /mnt/target /bin/sh -c 'mkdir -p /home/")
                    .append(user).append(" && chown \"$(id -u ").append(user)
                    .append("):$(id -g ").append(user).append(")\" /home/").append(user)
                    .append("' || fail_prov userhome $?\n")
                    .append("fi\n");
            if (runit || ubuntu2604 || "fedora".equals(runtimeProfile.distroId())) {
                sb.append(prepareUserConsole(user));
            }
            if (guestSpec.hasSudo()) {
                sb.append("\"$BB\" mkdir -p /mnt/target/etc/sudoers.d\n")
                        .append("\"$BB\" printf '# Orchestella owned sudo schema=1\\n%s ALL=(ALL) NOPASSWD:ALL\\n' ")
                        .append(safeUser).append(" > /mnt/target/etc/sudoers.d/99-orchestella-user || fail_prov sudo_write $?\n")
                        .append("\"$BB\" chmod 0440 /mnt/target/etc/sudoers.d/99-orchestella-user || fail_prov sudo_chmod $?\n")
                        .append("if [ -x /mnt/target").append(accountTools).append("visudo ]; then\n")
                        .append("    \"$BB\" chroot /mnt/target ").append(accountTools)
                        .append("visudo -cf /etc/sudoers.d/99-orchestella-user || fail_prov visudo $?\n")
                        .append("fi\n");
            }
            sb.append("\"$BB\" cp /guest-assets/etc/orchestella/instance-user /mnt/target/etc/orchestella/instance-user || fail_prov cp_inst_user $?\n")
                    .append("\"$BB\" chmod 0600 /mnt/target/etc/orchestella/instance-user || fail_prov chmod_inst_user $?\n")
                    .append("[ -f /mnt/target/etc/orchestella/instance-user ] && [ -d /mnt/target/home/")
                    .append(user).append(" ] || fail_prov verify_user 1\n");
        }
        if (hasProvisionPassword(guestSpec, arch)) {
            sb.append("\"$BB\" chroot /mnt/target ").append(accountTools)
                    .append("chpasswd < /guest-assets/etc/orchestella/.provision-chpasswd || fail_prov chpasswd $?\n");
        }
        if (arch || runit) {
            sb.append("\"$BB\" rm -f /mnt/target/etc/shadow- /mnt/target/etc/gshadow- ")
                    .append("/mnt/target/etc/passwd- /mnt/target/etc/group- || fail_prov clear_account_backups $?\n");
        }
        if (ubuntu2604) {
            // Cloudimg enables cloud-init units and ships build-time APT lists/locks.
            // Mask cloud-init so UML boots cleanly without stalling or overwriting identity,
            // and drop stale lists/locks before the guest performs signed APT updates.
            sb.append("for masked_cloud in cloud-init-local.service cloud-init-main.service ")
                    .append("cloud-init-network.service cloud-config.service cloud-final.service ")
                    .append("cloud-init-hotplugd.socket; do\n")
                    .append("    \"$BB\" ln -sf /dev/null \"/mnt/target/etc/systemd/system/$masked_cloud\" || :\n")
                    .append("done\n")
                    .append("\"$BB\" rm -rf /mnt/target/var/lib/apt/lists/* ")
                    .append("/mnt/target/var/lib/dpkg/lock /mnt/target/var/lib/dpkg/lock-frontend ")
                    .append("/mnt/target/var/lib/apt/lists/lock /mnt/target/var/cache/apt/archives/lock 2>/dev/null || :\n");
        }
        if (!arch && !rpmFamily && guestSpec != null && guestSpec.hasMirrorConfig()) {
            String mirrorName = guestSpec.mirrorConfigFileName();
            if (mirrorName.endsWith(".sources")) {
                sb.append("\"$BB\" mkdir -p /mnt/target/etc/apt/sources.list.d /mnt/target/var/lib/orchestella/apt-backup\n")
                        .append("for deb822 in ubuntu.sources debian.sources; do\n")
                        .append("    if [ -e \"/mnt/target/etc/apt/sources.list.d/$deb822\" ]; then\n")
                        .append("        \"$BB\" mv \"/mnt/target/etc/apt/sources.list.d/$deb822\" ")
                        .append("\"/mnt/target/var/lib/orchestella/apt-backup/$deb822\" || fail_prov backup_deb822 $?\n")
                        .append("    fi\n")
                        .append("done\n")
                        .append("if [ -e /mnt/target/etc/apt/sources.list ]; then\n")
                        .append("    \"$BB\" mv /mnt/target/etc/apt/sources.list /mnt/target/var/lib/orchestella/apt-backup/sources.list || fail_prov backup_sources_list $?\n")
                        .append("fi\n")
                        .append("\"$BB\" cp /guest-assets/etc/apt/").append(mirrorName)
                        .append(" /mnt/target/etc/apt/sources.list.d/").append(mirrorName)
                        .append(" || fail_prov cp_mirror $?\n")
                        .append("\"$BB\" chmod 0644 /mnt/target/etc/apt/sources.list.d/").append(mirrorName).append("\n");
            } else {
                sb.append("\"$BB\" mkdir -p /mnt/target/etc/apt /mnt/target/var/lib/orchestella/apt-backup\n")
                        .append("\"$BB\" cp /guest-assets/etc/apt/").append(mirrorName)
                        .append(" /mnt/target/etc/apt/").append(mirrorName)
                        .append(" || fail_prov cp_mirror $?\n")
                        .append("\"$BB\" chmod 0644 /mnt/target/etc/apt/").append(mirrorName).append("\n")
                        .append("for deb822 in ubuntu.sources debian.sources; do\n")
                        .append("    if [ -e \"/mnt/target/etc/apt/sources.list.d/$deb822\" ]; then\n")
                        .append("        \"$BB\" mv \"/mnt/target/etc/apt/sources.list.d/$deb822\" ")
                        .append("\"/mnt/target/var/lib/orchestella/apt-backup/$deb822\" || fail_prov backup_deb822 $?\n")
                        .append("    fi\n")
                        .append("done\n");
            }
        }
        if (!arch && !rpmFamily && !runit) {
            sb.append(": > /mnt/target/etc/machine-id 2>/dev/null || :\n")
                    .append("\"$BB\" chmod 0444 /mnt/target/etc/machine-id 2>/dev/null || :\n")
                    .append("\"$BB\" rm -f /mnt/target/var/lib/dbus/machine-id 2>/dev/null || :\n");
        }
        sb.append("[ -L /mnt/target/bin ] && [ -L /mnt/target/lib ] && [ -L /mnt/target/sbin ] || fail_prov verify_usrmerge 1\n")
                .append("[ -x /mnt/target/sbin/init ] || \"$BB\" chroot /mnt/target /usr/bin/test -x /sbin/init || fail_prov verify_init 1\n")
                .append("[ -x /mnt/target/usr/bin/orchestella-guest-agent ] || fail_prov verify_agent 1\n")
                .append("[ -x /mnt/target/usr/lib/orchestella/busybox ] || fail_prov verify_busybox 1\n")
                .append(buildProvisionFinish(okLine));
        return sb.toString();
    }

    // Only first provisioning stages the user profile. QA's root PTY still creates its own directory.
    static String prepareUserConsole(String user) {
        return """
                if [ -f /guest-assets/etc/profile.d/00-00-orchestella-user.sh ]; then
                    [ -x /mnt/target/usr/bin/su ] && [ -x /mnt/target/usr/bin/setpriv ] || fail_prov login_tools 1
                    "$BB" cp /guest-assets/etc/profile.d/00-00-orchestella-user.sh /mnt/target/etc/profile.d/00-00-orchestella-user.sh || fail_prov cp_user_profile $?
                    "$BB" chmod 0644 /mnt/target/etc/profile.d/00-00-orchestella-user.sh || fail_prov chmod_user_profile $?

                    parent=/mnt/target/mnt
                    [ ! -L "$parent" ] && [ -d "$parent" ] &&
                        [ "$("$BB" stat -c '%u:%g:%a' "$parent")" = 0:0:755 ] || fail_prov exchange_parent 1
                    uid=$("$BB" chroot /mnt/target /usr/bin/id -u @USER@) || fail_prov exchange_uid $?
                    gid=$("$BB" chroot /mnt/target /usr/bin/id -g @USER@) || fail_prov exchange_gid $?
                    # Runtime provisioning rejects root (uid/gid > 0), matching READ_CONSOLE_USER.
                    # QA probes (W0211Runit, W0105FullValidationProbe, w0211_distro_guest.sh)
                    # additionally require uid >= 1000 for the ordinary orchdev account.
                    [ "$uid" -gt 0 ] && [ "$gid" -gt 0 ] || fail_prov exchange_owner 1
                    # Plain mkdir rejects any existing entry, including a dangling link.
                    "$BB" mkdir -m 0700 "$parent/exchange" || fail_prov exchange_create $?
                    "$BB" chown "$uid:$gid" "$parent/exchange" || fail_prov exchange_chown $?
                    [ "$("$BB" stat -c '%u:%g:%a' "$parent/exchange")" = "$uid:$gid:700" ] || fail_prov exchange_verify 1
                fi
                """.replace("@USER@", shellQuote(user));
    }

    private static boolean hasProvisionPassword(GuestProvisionSpec guestSpec, boolean arch) {
        return guestSpec != null
                && (guestSpec.hasOrdinaryUser() || (arch && "root".equals(guestSpec.defaultUser())))
                && guestSpec.guestPassword() != null && !guestSpec.guestPassword().isEmpty();
    }

    // Fresh cloudimg only. Static /dev nodes exist even without the corresponding UML drivers.
    // The two trigger conditions are ORed: outside a UML disk boot keep the vendor behaviour.
    static String prepareResoluteHardware() {
        return """
                etc=/mnt/target/etc
                for dir in "$etc" "$etc/systemd" "$etc/systemd/system"; do
                    [ ! -L "$dir" ] && [ -d "$dir" ] || fail_prov unsafe_systemd_path 1
                done
                [ ! -L "$etc/fstab" ] || fail_prov unsafe_fstab 1
                if [ -s "$etc/fstab" ]; then
                    [ -f "$etc/fstab" ] || fail_prov unsafe_fstab 1
                    root_row='^([[:blank:]]*)LABEL=cloudimg-rootfs([[:blank:]]+/[[:blank:]]+ext4[[:blank:]]+)'
                    if "$BB" grep -Eq "$root_row" "$etc/fstab"; then
                        "$BB" chroot /mnt/target /usr/bin/sed -E -i "s@${root_row}@\\\\1/dev/ubda\\\\2@" /etc/fstab || fail_prov fix_fstab $?
                    fi
                fi
                hardware_condition() {
                    dir="$etc/systemd/system/$1.service.d"
                    [ ! -L "$dir" ] || fail_prov unsafe_unit_dir 1
                    "$BB" mkdir -p "$dir" || fail_prov mkdir_unit_dir $?
                    conf="$dir/orchestella-uml-hardware.conf"
                    [ ! -L "$conf" ] && [ ! -e "$conf" ] || fail_prov unsafe_unit_conf 1
                    "$BB" printf '[Unit]\\nConditionPathExists=|!/sys/block/ubda\\nConditionPathExists=|%s\\n' "$2" > "$conf" || fail_prov write_unit_conf $?
                }
                hardware_condition multipathd /sys/class/misc/device-mapper
                hardware_condition setvtrgb /sys/class/tty/tty0/active
                """;
    }

    private static String voidTarExtraction() {
        // The musl loader points into /usr/lib64, itself a relative symlink to lib.
        // Use Void's GNU tar for the real extraction, including hard links and file capabilities.
        return """
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=stage1_gnutar'
                "$BB" mkdir -p /tmp/gnutar/mnt/target || fail_prov prepare_gnutar $?
                stream_tar | "$BB" tar -xpf - -C /tmp/gnutar ./lib ./usr/lib ./usr/lib64 ./usr/bin/tar || fail_prov musl_tar $?
                check_decomp
                "$BB" chroot /tmp/gnutar /usr/bin/tar --version >/dev/null || fail_prov musl_loader $?
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=bind_and_stage2'
                "$BB" mount --bind /mnt/target /tmp/gnutar/mnt/target || fail_prov bind_target $?
                stream_tar | "$BB" chroot /tmp/gnutar /usr/bin/tar --numeric-owner -xpf - --xattrs --xattrs-include='*' -C /mnt/target
                tar_rc=$?
                "$BB" umount /tmp/gnutar/mnt/target || fail_prov unbind_target $?
                check_decomp
                [ "$tar_rc" -eq 0 ] || fail_prov untar "$tar_rc"
                """;
    }

    private static String prepareVoidGuest() {
        return """
                root=/mnt/target
                [ -x "$root/usr/bin/runit-init" ] && [ -x "$root/etc/runit/2" ] || fail_prov verify_runit 1
                [ -x "$root/usr/bin/xbps-install" ] && [ -x "$root/usr/bin/xbps-query" ] || fail_prov verify_xbps 1
                [ -s "$root/usr/lib/libc.so" ] && [ -s "$root/etc/ssl/certs/ca-certificates.crt" ] || fail_prov verify_musl 1
                "$BB" grep -Fxq 'repository=https://repo-default.voidlinux.org/current/aarch64' \
                    "$root/usr/share/xbps.d/00-repository-main.conf" || fail_prov verify_repo 1
                set -- "$root"/var/db/xbps/keys/*.plist
                [ -s "$1" ] || fail_prov verify_keys 1
                # Never retain the upstream root password or expose stock virtual-console logins.
                "$BB" chroot "$root" /usr/bin/usermod -p '!' root || fail_prov lock_root $?
                services="$root/etc/runit/runsvdir/default"
                [ -d "$services" ] || fail_prov verify_runsvdir 1
                "$BB" rm -f "$services"/agetty-tty* || fail_prov remove_getty $?
                # Early stage 3 precedes the filesystem shutdown scripts. QA verifies the previous boot ID.
                marker="$root/etc/runit/shutdown.d/00-orchestella.sh"
                [ -d "$root/etc/runit/shutdown.d" ] && [ ! -e "$marker" ] || fail_prov shutdown_hook 1
                "$BB" printf '%s\\n' 'cat /proc/sys/kernel/random/boot_id > /var/lib/orchestella/provision/runit-stopped' \
                    > "$marker" || fail_prov shutdown_hook $?
                # Stage 2 runs rc.local synchronously before runsvdir. Credentials change on every boot.
                "$BB" printf '\\n/usr/lib/orchestella/setup-creds.sh\\n' >> "$root/etc/rc.local" || fail_prov rc_local $?
                "$BB" chmod 0755 "$root/etc/rc.local" || fail_prov rc_mode $?
                for svc in agent network console; do
                    dir="$services/orchestella-$svc"
                    "$BB" mkdir "$dir" || fail_prov runit_dir $?
                    case "$svc" in
                        agent) command='test -s /run/orchestella/bridge.token && exec /usr/lib/orchestella/guest-agent-launcher.sh' ;;
                        network) command='exec /usr/lib/orchestella/uml-network.sh' ;;
                        console) command='exec /usr/bin/setsid -c /etc/orchestella/login-shell.sh 0<>/dev/tty0 1>&0 2>&0' ;;
                    esac
                    "$BB" printf '#!/bin/sh\\n%s\\n' "$command" > "$dir/run" || fail_prov runit_write $?
                    "$BB" chmod 0755 "$dir/run" || fail_prov runit_mode $?
                done
                """;
    }

    private static String gnuTarExtraction() {
        return """
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=stage1_gnutar'
                "$BB" mkdir -p /tmp/gnutar /tmp/gnutar/mnt/target
                stream_tar | "$BB" tar -xpf - -C /tmp/gnutar ./bin ./lib ./sbin ./usr/bin/tar ./usr/lib/ld-linux-aarch64.so.1 ./usr/lib/aarch64-linux-gnu 2>/dev/null || :
                if [ ! -x /tmp/gnutar/usr/bin/tar ]; then
                    rm -rf /tmp/gnutar/*
                    "$BB" mkdir -p /tmp/gnutar/mnt/target
                    stream_tar | "$BB" tar -xpf - -C /tmp/gnutar bin lib sbin usr/bin/tar usr/lib/ld-linux-aarch64.so.1 usr/lib/aarch64-linux-gnu 2>/dev/null || :
                fi
                check_decomp
                [ -x /tmp/gnutar/usr/bin/tar ] || fail_prov gnutar_bootstrap 1
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=bind_and_stage2'
                "$BB" mount --bind /mnt/target /tmp/gnutar/mnt/target || fail_prov bind_target $?
                stream_tar | "$BB" chroot /tmp/gnutar /usr/bin/tar --numeric-owner -xpf - --acls --xattrs --xattrs-include='*' --keep-directory-symlink -C /mnt/target
                tar_rc=$?
                "$BB" umount /tmp/gnutar/mnt/target || fail_prov unbind_target $?
                check_decomp
                [ "$tar_rc" -eq 0 ] || fail_prov untar "$tar_rc"
                """;
    }

    private static String archTarExtraction() {
        // Arch's bsdtar reads both libarchive and SCHILY metadata from the signed rootfs.
        // Keep just the loader and extractor dependencies in tmpfs during the second pass.
        return """
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=stage1_bsdtar'
                "$BB" mkdir -p /tmp/gnutar/mnt/target || fail_prov prepare_bsdtar $?
                bootstrap_bsdtar() {
                    local prefix="$1"
                    stream_tar | "$BB" tar -xpf - -C /tmp/gnutar \\
                        "${prefix}lib" "${prefix}usr/bin/bsdtar" \\
                        "${prefix}usr/lib/ld-linux-aarch64.so.1" \\
                        "${prefix}usr/lib/libarchive.so.*" "${prefix}usr/lib/libc.so.*" \\
                        "${prefix}usr/lib/libacl.so.*" "${prefix}usr/lib/libattr.so.*" \\
                        "${prefix}usr/lib/libcrypto.so.*" "${prefix}usr/lib/libbrotli*.so.*" \\
                        "${prefix}usr/lib/libz.so.*" "${prefix}usr/lib/libzstd.so.*" \\
                        "${prefix}usr/lib/liblz4.so.*" "${prefix}usr/lib/liblzma.so.*" \\
                        "${prefix}usr/lib/libbz2.so.*" "${prefix}usr/lib/libxml2.so.*" \\
                        "${prefix}usr/lib/libicu*.so.*" "${prefix}usr/lib/libm.so.*" \\
                        "${prefix}usr/lib/libstdc++.so.*" "${prefix}usr/lib/libgcc_s.so.*"
                }
                bootstrap_bsdtar ./ 2>/dev/null || :
                if [ ! -x /tmp/gnutar/usr/bin/bsdtar ]; then
                    "$BB" rm -rf /tmp/gnutar
                    "$BB" mkdir -p /tmp/gnutar/mnt/target || fail_prov prepare_bsdtar $?
                    bootstrap_bsdtar '' 2>/dev/null || :
                fi
                check_decomp
                "$BB" chroot /tmp/gnutar /usr/bin/bsdtar --version >/dev/null || fail_prov bsdtar_bootstrap $?
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=bind_and_stage2'
                "$BB" mount --bind /mnt/target /tmp/gnutar/mnt/target || fail_prov bind_target $?
                stream_tar | "$BB" chroot /tmp/gnutar /usr/bin/bsdtar --numeric-owner -xpf - --acls --xattrs --fflags -C /mnt/target
                tar_rc=$?
                "$BB" umount /tmp/gnutar/mnt/target || fail_prov unbind_target $?
                check_decomp
                [ "$tar_rc" -eq 0 ] || fail_prov untar "$tar_rc"
                """;
    }

    private static String rpmTarExtraction() {
        // The RPM userspace is glibc + /usr/lib64 with a symlinked /bin, /lib, /lib64, /sbin.
        // Bootstrap only the loader and the dynamic closure of GNU tar, then hand the tar stream
        // to the distro's own tar so ACLs, xattrs and directory symlinks survive the copy.
        return """
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=stage1_gnutar'
                "$BB" mkdir -p /tmp/gnutar/mnt/target || fail_prov prepare_gnutar $?
                bootstrap_gnutar() {
                    local prefix="$1"
                    # Fedora 45 builds libselinux against libsepol.so.2 and libgcc_s; the
                    # Rocky 9 closure predates that. libgcc_s.so.1 is a symlink to
                    # libgcc_s-16-20260819.so.1, which the ".so.*" globs can never match, so
                    # the whole name family is taken instead (device evidence 2026-12-01:
                    # "error while loading shared libraries: libgcc_s.so.1").
                    stream_tar | "$BB" tar -xpf - -C /tmp/gnutar \\
                        "${prefix}bin" "${prefix}lib" "${prefix}lib64" "${prefix}sbin" \\
                        "${prefix}usr/bin/tar" \\
                        "${prefix}usr/lib/ld-linux-aarch64.so.1" \\
                        "${prefix}usr/lib64/ld-linux-aarch64.so.1" \\
                        "${prefix}usr/lib64/libc.so.*" "${prefix}usr/lib64/libacl.so.*" \\
                        "${prefix}usr/lib64/libselinux.so.*" \\
                        "${prefix}usr/lib64/libpcre2-8.so.*" \\
                        "${prefix}usr/lib64/libsepol.so.*" \\
                        "${prefix}usr/lib64/libgcc_s*" 2>/dev/null || :
                }
                bootstrap_gnutar ./ || :
                if [ ! -x /tmp/gnutar/usr/bin/tar ]; then
                    "$BB" rm -rf /tmp/gnutar
                    "$BB" mkdir -p /tmp/gnutar/mnt/target || fail_prov prepare_gnutar $?
                    bootstrap_gnutar '' || :
                fi
                check_decomp
                "$BB" chroot /tmp/gnutar /usr/bin/tar --version >/dev/null
                bs_rc=$?
                if [ "$bs_rc" -ne 0 ]; then
                    # A 127 here is the loader talking, not tar: keep the closure listing and
                    # the loader message so a missing soname or a lost symlink is visible.
                    "$BB" echo "ORC_PROV_DETAIL=loader:$("$BB" chroot /tmp/gnutar /usr/bin/tar --version 2>&1 | "$BB" head -n 3 | "$BB" tr '\n' ' ')"
                    "$BB" echo "ORC_PROV_DETAIL=lib64:$("$BB" ls /tmp/gnutar/usr/lib64 2>&1 | "$BB" tr '\n' ',')"
                    "$BB" echo "ORC_PROV_DETAIL=lib:$("$BB" ls /tmp/gnutar/usr/lib 2>&1 | "$BB" tr '\n' ',')"
                    "$BB" echo "ORC_PROV_DETAIL=roots:$("$BB" ls -l /tmp/gnutar 2>&1 | "$BB" tr '\n' ',')"
                    fail_prov gnutar_bootstrap "$bs_rc"
                fi
                "$BB" echo 'ORCHESTELLA_PROVISION_STEP=bind_and_stage2'
                "$BB" mount --bind /mnt/target /tmp/gnutar/mnt/target || fail_prov bind_target $?
                # CONFIG_EXT4_FS_SECURITY=y is on, while missing CONFIG_SECURITY_SELINUX /
                # SELinux LSM in the current full-profile kernel causes security.selinux
                # writes to return EOPNOTSUPP and GNU tar aborts extraction (Fedora 45 ships
                # 20,612 labelled entries; Rocky 9 ships none). Gate exclusion dynamically on
                # runtime SELinux LSM presence so a future SELinux-capable kernel preserves
                # all security.selinux labels while non-SELinux kernels still preserve
                # capabilities, ACLs, and user.* xattrs.
                selinux_xattr_opt='--xattrs-exclude=security.selinux'
                if [ -d /sys/fs/selinux ] || "$BB" grep -qw selinux /sys/kernel/security/lsm 2>/dev/null; then
                    selinux_xattr_opt=''
                fi
                stream_tar | "$BB" chroot /tmp/gnutar /usr/bin/tar --numeric-owner -xpf - --acls --xattrs --xattrs-include='*' $selinux_xattr_opt --keep-directory-symlink -C /mnt/target
                tar_rc=$?
                "$BB" umount /tmp/gnutar/mnt/target || fail_prov unbind_target $?
                check_decomp
                [ "$tar_rc" -eq 0 ] || fail_prov untar "$tar_rc"
                """;
    }

    private static String prepareRpmGuest(String distroId) {
        String packageManagerChecks = "opensuse".equals(distroId)
                ? """
                        [ -f /mnt/target/etc/zypp/zypp.conf ] || [ -f /mnt/target/usr/etc/zypp/zypp.conf ] || fail_prov verify_zypp_config 1
                        repo_visible=0
                        for repo_dir in /mnt/target/etc/zypp/repos.d /mnt/target/usr/etc/zypp/repos.d; do
                            for repo_file in "$repo_dir"/*.repo; do
                                [ -f "$repo_file" ] || continue
                                repo_visible=1
                            done
                        done
                        for svc_file in /mnt/target/etc/zypp/services.d/*.service; do
                            [ -f "$svc_file" ] || continue
                            repo_visible=1
                        done
                        [ "$repo_visible" -eq 1 ] || fail_prov verify_zypp_repos 1
                        "$BB" mkdir -p /mnt/target/var/lib/zypp /mnt/target/var/cache/zypp /mnt/target/var/log || fail_prov prepare_zypp_state $?
                        "$BB" chmod 0755 /mnt/target/var/lib/zypp /mnt/target/var/cache/zypp || fail_prov chmod_zypp_state $?
                        if [ ! -s /mnt/target/etc/fstab ]; then
                            "$BB" printf '# Orchestella UML persistent ext4 root\\n/dev/ubda / ext4 defaults,noatime 0 0\\n' > /mnt/target/etc/fstab || fail_prov write_fstab $?
                            "$BB" chmod 0644 /mnt/target/etc/fstab || fail_prov chmod_fstab $?
                        fi
                        """
                : """
                        [ -f /mnt/target/etc/dnf/dnf.conf ] || fail_prov verify_dnf_config 1
                        repo_visible=0
                        for repo_dir in /mnt/target/etc/yum.repos.d /mnt/target/usr/share/dnf5/repos.d; do
                            for repo_file in "$repo_dir"/*.repo; do
                                [ -f "$repo_file" ] || continue
                                repo_visible=1
                            done
                        done
                        [ "$repo_visible" -eq 1 ] || fail_prov verify_dnf_repos 1
                        "$BB" mkdir -p /mnt/target/var/lib/dnf /mnt/target/var/cache/dnf /mnt/target/var/log || fail_prov prepare_dnf_state $?
                        "$BB" chmod 0755 /mnt/target/var/lib/dnf /mnt/target/var/cache/dnf || fail_prov chmod_dnf_state $?
                        """;
        return """
                "$BB" chroot /mnt/target /usr/bin/sh -c 'test -x /sbin/init' || fail_prov verify_native_init $?
                "$BB" chroot /mnt/target /usr/sbin/usermod -p '!' root || fail_prov lock_snapshot_root $?
                if [ ! -f /mnt/target/var/lib/rpm/rpmdb.sqlite ] && [ ! -f /mnt/target/usr/lib/sysimage/rpm/rpmdb.sqlite ] && [ ! -f /mnt/target/usr/lib/sysimage/rpm/Packages.db ] && [ ! -f /mnt/target/var/lib/rpm/Packages.db ]; then
                    fail_prov verify_rpmdb 1
                fi
                """
                + packageManagerChecks
                + String.format(Locale.ROOT, """
                "$BB" rm -f /mnt/target/etc/machine-id || fail_prov clear_machine_id $?
                "$BB" cp /guest-assets/etc/machine-id /mnt/target/etc/machine-id || fail_prov copy_machine_id $?
                "$BB" chmod 0444 /mnt/target/etc/machine-id || fail_prov chmod_machine_id $?
                available_kib=$("$BB" df -Pk /mnt/target | "$BB" awk 'NR == 2 {print $4}')
                [ "$available_kib" -ge %d ] || fail_prov upgrade_headroom 1
                """, RPM_UPGRADE_HEADROOM_BYTES / 1024L);
    }

    private static String prepareArchGuest() {
        return String.format(Locale.ROOT, """
                alpm_uid=$("$BB" chroot /mnt/target /usr/bin/id -u alpm) || fail_prov alpm_account $?
                [ "$alpm_uid" -gt 0 ] || fail_prov alpm_account 1
                download_user=$("$BB" chroot /mnt/target /usr/bin/pacman-conf DownloadUser) || fail_prov pacman_download_user $?
                [ "$download_user" = alpm ] || fail_prov pacman_download_user 1
                "$BB" chroot /mnt/target /usr/bin/usermod -p '!' root || fail_prov lock_snapshot_root $?
                if "$BB" chroot /mnt/target /usr/bin/id -u alarm >/dev/null 2>&1; then
                    "$BB" chroot /mnt/target /usr/bin/userdel -r alarm || fail_prov remove_snapshot_login $?
                fi
                for unit in sshd.service sshd.socket; do
                    for target in /mnt/target/etc/systemd/system/*.wants /mnt/target/etc/systemd/system/*.requires; do
                        [ -d "$target" ] || continue
                        "$BB" rm -f "$target/$unit" || fail_prov disable_snapshot_ssh $?
                    done
                done
                "$BB" rm -f /mnt/target/root/.ssh/authorized_keys /mnt/target/root/.ssh/authorized_keys2 /mnt/target/etc/ssh/ssh_host_* || fail_prov reset_snapshot_ssh $?
                "$BB" rm -f /mnt/target/etc/machine-id /mnt/target/var/lib/dbus/machine-id || fail_prov clear_machine_id $?
                "$BB" cp /guest-assets/etc/machine-id /mnt/target/etc/machine-id || fail_prov copy_machine_id $?
                "$BB" chmod 0444 /mnt/target/etc/machine-id || fail_prov chmod_machine_id $?
                "$BB" mkdir -p /mnt/target/var/lib/dbus || fail_prov prepare_dbus_id $?
                "$BB" ln -s ../../../etc/machine-id /mnt/target/var/lib/dbus/machine-id || fail_prov link_dbus_id $?
                available_kib=$("$BB" df -Pk /mnt/target | "$BB" awk 'NR == 2 {print $4}')
                [ "$available_kib" -ge %d ] || fail_prov upgrade_headroom 1
                """, ARCH_UPGRADE_HEADROOM_BYTES / 1024L);
    }

    private static String buildProvisionPreamble(
            String safeParent, String ext4MountOpts, boolean mountTmpfs, boolean readOnlySeed) {
        return buildProvisionPreamble(safeParent, ext4MountOpts, mountTmpfs, readOnlySeed, "192m");
    }

    private static String buildProvisionPreamble(
            String safeParent,
            String ext4MountOpts,
            boolean mountTmpfs,
            boolean readOnlySeed,
            String tmpfsSize) {
        return "#!/bin/busybox sh\n"
                + "set -u\n"
                + "BB=/bin/busybox\n"
                + "PATH=/sbin:/bin:/usr/sbin:/usr/bin\n"
                + "export PATH\n"
                + "fail_prov() {\n"
                + "    \"$BB\" printf 'ORCHESTELLA_UML_PROVISION_FAIL step=%s rc=%s\\n' \"$1\" \"$2\"\n"
                + "    \"$BB\" umount /tmp/gnutar/mnt/target 2>/dev/null || :\n"
                + "    \"$BB\" umount /mnt/seed 2>/dev/null || :\n"
                + "    \"$BB\" umount /mnt/target 2>/dev/null || :\n"
                + "    \"$BB\" sync 2>/dev/null || :\n"
                + "    \"$BB\" poweroff -f 2>/dev/null || :\n"
                + "    exit 1\n"
                + "}\n"
                + "\"$BB\" mkdir -p /tmp /mnt/target /mnt/seed /dev\n"
                + (mountTmpfs
                        ? "\"$BB\" mount -t tmpfs -o size=" + tmpfsSize + ",mode=1777 tmpfs /tmp || fail_prov mount_tmpfs $?\n"
                        : "")
                + "[ -b /dev/ubda ] || \"$BB\" mknod -m 0660 /dev/ubda b 98 0 || fail_prov ubda_node $?\n"
                + "MKE2FS_CONFIG=/etc/mke2fs.conf /sbin/mkfs.ext4 -F -q -m 1 -L orchestella-root /dev/ubda || fail_prov mkfs $?\n"
                + ("umask=0000".equals(ext4MountOpts)
                        ? "\"$BB\" mount -t ext4 /dev/ubda /mnt/target || fail_prov mount_target $?\n"
                        : "\"$BB\" mount -t ext4 -o " + ext4MountOpts + " /dev/ubda /mnt/target || fail_prov mount_target $?\n")
                + "\"$BB\" mount -t hostfs -o " + (readOnlySeed ? "ro," : "") + safeParent
                + " none /mnt/seed || fail_prov mount_seed $?\n";
    }

    private static String buildProvisionFinish(String okLine) {
        return "\"$BB\" printf 'probe' >/mnt/target/tmp/.w302-hl-a && \"$BB\" chown 1000:1000 /mnt/target/tmp/.w302-hl-a && \"$BB\" ln /mnt/target/tmp/.w302-hl-a /mnt/target/tmp/.w302-hl-b || fail_prov verify_posix 1\n"
                + "\"$BB\" rm -f /mnt/target/tmp/.w302-hl-a /mnt/target/tmp/.w302-hl-b\n"
                + "\"$BB\" echo 'ORCHESTELLA_PROVISION_STEP=syncing'\n"
                + "\"$BB\" sync\n"
                + "\"$BB\" echo 'ORCHESTELLA_PROVISION_STEP=sync_done'\n"
                + "\"$BB\" umount /mnt/target || fail_prov umount_target $?\n"
                + "\"$BB\" sync\n"
                + "\"$BB\" printf '" + okLine + "\\n'\n"
                + "\"$BB\" poweroff -f 2>/dev/null || :\n"
                + "exit 0\n";
    }

    private static String expectedSuccessLine(
            String instanceId, String distroId, String sha256, String volumeId) {
        return "ORCHESTELLA_UML_PROVISION_OK version=" + PROVISION_MARKER_VERSION
                + " instance=" + sanitizeSegment(instanceId)
                + " distro=" + sanitizeSegment(distroId)
                + " sha256=" + sha256
                + " volume_id=" + sanitizeSegment(volumeId)
                + " fstype=ext4";
    }

    private static String formatProvisionMarker(ProvisionRequest request, String volumeId) {
        UmlDistroRuntimeProfile runtimeProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                request.seedInput().distroId(), request.seedInput().distroVersion(), request.kernelProfile());
        Path seedFile = request.seedInput().verifiedTarPath().getFileName();
        String sourceFile = seedFile != null ? seedFile.toString() : "";
        String codenameLine = "ubuntu".equals(runtimeProfile.distroId())
                ? "distro_codename=" + OfficialUbuntuCatalog.resolveCodename(runtimeProfile.version()) + "\n"
                : "";
        return "marker_version=" + PROVISION_MARKER_VERSION + "\n"
                + "instance_id=" + request.instanceId() + "\n"
                + "distro_id=" + runtimeProfile.distroId() + "\n"
                + "distro_version=" + request.seedInput().distroVersion() + "\n"
                + codenameLine
                + "source_file=" + sourceFile + "\n"
                + "archive_format=" + runtimeProfile.archiveFormat().name() + "\n"
                + "rootfs_sha256=" + request.seedInput().expectedSha256().toLowerCase(Locale.ROOT) + "\n"
                + "kernel_profile=" + runtimeProfile.profileDescriptor().profileId() + "\n"
                + "init_path=" + runtimeProfile.markerInitPath() + "\n"
                + "volume_id=" + volumeId + "\n"
                + "shell_bundle=" + UmlGuestShellAssets.bundleVersion() + "\n"
                + "format=RAW_SPARSE_EXT4\n";
    }

    private static String stripCommentLines(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (String line : text.split("\\r?\\n")) {
            if (!line.trim().startsWith("#")) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static void createSparseFile(Path path, long sizeBytes) throws IOException {
        try {
            writeSparseFile(path, sizeBytes, true);
        } catch (UnsupportedOperationException unsupported) {
            // Not every host file system advertises sparse files; the volume stays correct.
            writeSparseFile(path, sizeBytes, false);
        }
    }

    private static void writeSparseFile(Path path, long sizeBytes, boolean sparse) throws IOException {
        try (SeekableByteChannel channel = Files.newByteChannel(
                path,
                sparse
                        ? new StandardOpenOption[] {
                                StandardOpenOption.CREATE_NEW,
                                StandardOpenOption.SPARSE,
                                StandardOpenOption.WRITE}
                        : new StandardOpenOption[] {
                                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE})) {
            channel.position(sizeBytes - 1L);
            channel.write(ByteBuffer.wrap(new byte[] {0}));
        }
    }

    private static void moveFileIntoPlace(Path source, Path target) throws IOException {
        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean attestsPin(Path sidecar, String expectedPin) throws IOException {
        for (String line : Files.readAllLines(sidecar, StandardCharsets.UTF_8)) {
            if (line.startsWith("pin=")) {
                String actual = line.substring(4).trim().toLowerCase(Locale.ROOT);
                return MessageDigest.isEqual(
                        expectedPin.getBytes(StandardCharsets.US_ASCII),
                        actual.getBytes(StandardCharsets.US_ASCII));
            }
        }
        return false;
    }

    private static String sha256Hex(Path path, ProvisionRequest request) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                validateCurrentGeneration(request);
                digest.update(buf, 0, n);
            }
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static void drainStream(
            UmlProcessHandle handle, ByteArrayOutputStream out, Consumer<ProvisionPhase> progress) {
        try (InputStream in = handle.terminalOutput()) {
            byte[] buf = new byte[4096];
            ByteArrayOutputStream line = new ByteArrayOutputStream(96);
            int n;
            while ((n = in.read(buf)) != -1) {
                int remaining = MAX_GUEST_OUTPUT_BYTES - out.size();
                if (remaining > 0) {
                    out.write(buf, 0, Math.min(n, remaining));
                }
                for (int i = 0; i < n; i++) {
                    if (buf[i] == '\n') {
                        reportGuestProgress(progress, new String(line.toByteArray(), StandardCharsets.US_ASCII).trim());
                        line.reset();
                    } else if (line.size() < 96) {
                        line.write(buf[i]);
                    }
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void reportGuestProgress(Consumer<ProvisionPhase> progress, String line) {
        if (!line.startsWith(PROVISION_STEP_PREFIX)) {
            return;
        }
        ProvisionPhase phase = switch (line.substring(PROVISION_STEP_PREFIX.length())) {
            case "stage1_gnutar", "stage1_bsdtar" -> ProvisionPhase.BOOTSTRAPPING_EXTRACTOR;
            case "bind_and_stage2" -> ProvisionPhase.EXTRACTING;
            case "syncing" -> ProvisionPhase.SYNCING;
            default -> null;
        };
        if (phase != null) {
            reportProgress(progress, phase);
        }
    }

    private static void reportProgress(Consumer<ProvisionPhase> progress, ProvisionPhase phase) {
        try {
            progress.accept(phase);
        } catch (RuntimeException ignored) {
            // An observer cannot change whether a verified root volume is published.
        }
    }

    private static void closeQuietly(UmlProcessHandle handle) {
        try {
            handle.controlInput().close();
        } catch (IOException | RuntimeException ignored) {
        }
        try {
            handle.controlOutput().close();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void writeUtf8(Path target, String content, int mode, boolean executable)
            throws IOException {
        writeRawBytes(
                target,
                content.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8),
                mode,
                executable);
    }

    private static void writeRawBytes(Path target, byte[] bytes, int mode, boolean executable)
            throws IOException {
        Files.write(
                target,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        applyModeBestEffort(target, mode);
        if (executable) {
            target.toFile().setReadable(true, false);
            target.toFile().setExecutable(true, false);
        } else {
            target.toFile().setReadable(true, (mode & 0077) == 0);
        }
    }

    private static void applyModeBestEffort(Path target, int mode) {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        try {
            Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
            if ((mode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
            if ((mode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
            if ((mode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
            if ((mode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
            if ((mode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
            if ((mode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
            if ((mode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
            if ((mode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
            if ((mode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(target, perms);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(root);
            return;
        }
        List<Path> entries;
        try (var walk = Files.walk(root)) {
            entries = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
        }
        for (Path entry : entries) {
            Files.deleteIfExists(entry);
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            deleteRecursively(path);
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static boolean containsParentDotSegment(Path path) {
        for (Path segment : path) {
            if ("..".equals(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    private static String sanitizeSegment(String value) {
        String cleaned = value.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "seg";
        }
        return SAFE_HOST_SEGMENT.matcher(cleaned).matches() ? cleaned : cleaned.substring(0, Math.min(80, cleaned.length()));
    }

    private static String sanitizeHostname(String hostname) {
        if (hostname == null || hostname.isBlank()) {
            return "orchestella-uml";
        }
        String cleaned = hostname.replaceAll("[^A-Za-z0-9-]", "");
        return cleaned.isEmpty() ? "orchestella-uml" : cleaned;
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String provisionDiagnostic(String log) {
        String last = "";
        String lastFailure = "";
        String lastStep = "";
        StringBuilder details = new StringBuilder();
        for (String line : log.split("\\r?\\n")) {
            if (!line.isBlank()) {
                last = line.trim();
                if (last.startsWith(PROVISION_FAILURE_PREFIX)) {
                    lastFailure = last;
                } else if (last.startsWith(PROVISION_STEP_PREFIX)) {
                    lastStep = last;
                } else if (last.startsWith(PROVISION_DETAIL_PREFIX)) {
                    // Guest-side context for an opaque step code (bootstrap closure, loader
                    // message). Without it a 127 is indistinguishable from a missing lib.
                    if (details.length() > 0) {
                        details.append(" | ");
                    }
                    details.append(last.substring(PROVISION_DETAIL_PREFIX.length()));
                }
            }
        }
        String primary = lastFailure.isEmpty() ? (lastStep.isEmpty() ? last : lastStep) : lastFailure;
        return details.length() == 0 ? primary : primary + " [" + details + "]";
    }
}
