package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.DeviceCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.UUID;

/**
 * Strategy-neutral, multi-distro instance creator driven by {@link DistroManifest}.
 *
 * <p>Verifies the rootfs input against the pinned manifest before any persistent
 * root volume or instance metadata is created. Fails closed on any hash or size mismatch.
 */
public class DistroInstanceCreator {
    public static final long DEFAULT_ROOT_VOLUME_BYTES = 2L * 1024L * 1024L * 1024L;

    private final DistroManifest manifest;
    private final InstanceLifecycle.Controller controller;
    private final Path privateDirectory;
    private final long rootVolumeBytes;
    private final StorageContract.StorageSpaceChecker spaceChecker;
    private final CreationGuard guard;

    /** A stop may abort verification, but it must never race volume or metadata creation. */
    public interface CreationGuard {
        default void checkpoint() {}
        default void beforeCommit() {}
    }

    public DistroInstanceCreator(
            DistroManifest manifest,
            InstanceLifecycle.Controller controller,
            Path privateDirectory) {
        this(manifest, controller, privateDirectory, DEFAULT_ROOT_VOLUME_BYTES, new StorageContract.DefaultStorageSpaceChecker());
    }

    public DistroInstanceCreator(
            DistroManifest manifest,
            InstanceLifecycle.Controller controller,
            Path privateDirectory,
            long rootVolumeBytes) {
        this(manifest, controller, privateDirectory, rootVolumeBytes, new StorageContract.DefaultStorageSpaceChecker());
    }

    public DistroInstanceCreator(
            DistroManifest manifest,
            InstanceLifecycle.Controller controller,
            Path privateDirectory,
            StorageContract.StorageSpaceChecker spaceChecker) {
        this(manifest, controller, privateDirectory, DEFAULT_ROOT_VOLUME_BYTES, spaceChecker);
    }

    public DistroInstanceCreator(
            DistroManifest manifest,
            InstanceLifecycle.Controller controller,
            Path privateDirectory,
            long rootVolumeBytes,
            StorageContract.StorageSpaceChecker spaceChecker) {
        this(manifest, controller, privateDirectory, rootVolumeBytes, spaceChecker, new CreationGuard() {});
    }

    public DistroInstanceCreator(
            DistroManifest manifest,
            InstanceLifecycle.Controller controller,
            Path privateDirectory,
            long rootVolumeBytes,
            StorageContract.StorageSpaceChecker spaceChecker,
            CreationGuard guard) {
        this.guard = Objects.requireNonNull(guard, "guard");
        this.manifest = Objects.requireNonNull(manifest, "manifest");
        this.controller = Objects.requireNonNull(controller, "controller");
        this.privateDirectory = Objects.requireNonNull(privateDirectory, "privateDirectory").toAbsolutePath().normalize();
        if (rootVolumeBytes <= 0) {
            throw new IllegalArgumentException("rootVolumeBytes must be positive");
        }
        this.rootVolumeBytes = rootVolumeBytes;
        this.spaceChecker = Objects.requireNonNull(spaceChecker, "spaceChecker");
    }

    public DistroManifest manifest() {
        return manifest;
    }

    public long rootVolumeBytes() {
        return rootVolumeBytes;
    }

    public StorageContract.StorageSpaceChecker spaceChecker() {
        return spaceChecker;
    }

    public InstanceLifecycle.Instance create(InputStream archive, long declaredSize) throws IOException {
        return create(archive, declaredSize, VmHardwareConfig.defaultConfig());
    }

    public InstanceLifecycle.Instance create(InputStream archive, long declaredSize, VmHardwareConfig hardwareConfig) throws IOException {
        return create(archive, declaredSize, hardwareConfig, io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig.defaultRoot());
    }

    public InstanceLifecycle.Instance create(
            InputStream archive,
            long declaredSize,
            VmHardwareConfig hardwareConfig,
            io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig) throws IOException {
        return create(
                archive,
                declaredSize,
                hardwareConfig,
                userConfig,
                null,
                ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent());
    }

    /**
     * W3-05 (R-05) creation entrypoint with optional device support-floor gate and explicit
     * execution identity. Refuses creation before staging any archive or creating any root volume
     * when {@code deviceFloor} reports the device below the Full Linux support floor.
     */
    public InstanceLifecycle.Instance create(
            InputStream archive,
            long declaredSize,
            VmHardwareConfig hardwareConfig,
            io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig,
            DeviceCapabilityEvaluator.Assessment deviceFloor,
            ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity) throws IOException {
        return create(archive, declaredSize, hardwareConfig, userConfig, deviceFloor, executionIdentity, null);
    }

    public InstanceLifecycle.Instance create(
            InputStream archive,
            long declaredSize,
            VmHardwareConfig hardwareConfig,
            io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig,
            DeviceCapabilityEvaluator.Assessment deviceFloor,
            ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity,
            String kernelProfile) throws IOException {
        return create(archive, declaredSize, hardwareConfig, userConfig, deviceFloor,
                executionIdentity, kernelProfile, false);
    }

    /** Verifies the private download in place, without allocating a second copy of the archive. */
    public InstanceLifecycle.Instance createFromStagedArchive(
            VmHardwareConfig hardwareConfig,
            io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig,
            DeviceCapabilityEvaluator.Assessment deviceFloor,
            ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity,
            String kernelProfile) throws IOException {
        Path archive = privateDirectory.resolve("distro-inputs").resolve(manifest.rootfsFileName());
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("staged rootfs archive missing or invalid");
        }
        long size = Files.size(archive);
        try (InputStream input = Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS)) {
            return create(input, size, hardwareConfig, userConfig, deviceFloor,
                    executionIdentity, kernelProfile, true);
        }
    }

    private InstanceLifecycle.Instance create(
            InputStream archive,
            long declaredSize,
            VmHardwareConfig hardwareConfig,
            io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig,
            DeviceCapabilityEvaluator.Assessment deviceFloor,
            ExecutionPolicyContract.InstanceExecutionIdentity executionIdentity,
            String kernelProfile,
            boolean alreadyStaged) throws IOException {
        Objects.requireNonNull(archive, "archive");
        Objects.requireNonNull(hardwareConfig, "hardwareConfig");
        Objects.requireNonNull(userConfig, "userConfig");
        ExecutionPolicyContract.InstanceExecutionIdentity resolvedIdentity =
                executionIdentity != null
                        ? executionIdentity
                        : ExecutionPolicyContract.InstanceExecutionIdentity.legacyAbsent();
        if (deviceFloor != null && !deviceFloor.canCreateFullLinuxInstance()) {
            String reason = deviceFloor.refusalReason() != null
                    ? deviceFloor.refusalReason()
                    : "设备未达到 Full Linux 最低支持地板";
            ExecutionPolicyContract.LaunchDiagnostic refusalDiagnostic =
                    new ExecutionPolicyContract.LaunchDiagnostic(
                            resolvedIdentity,
                            null,
                            new ExecutionPolicyContract.PreflightVerdict(
                                    ExecutionPolicyContract.PreflightStatus.REFUSED,
                                    ExecutionPolicyContract.PreflightCode.DEVICE_FLOOR_UNSUPPORTED,
                                    reason),
                            ExecutionPolicyContract.FallbackReason.NONE,
                            null,
                            System.currentTimeMillis());
            throw new ExecutionPolicyContract.ExecutionPolicyRefusalException(refusalDiagnostic);
        }
        InputStream checked = new FilterInputStream(archive) {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                guard.checkpoint();
                return in.read(bytes, offset, length);
            }

            @Override
            public int read() throws IOException {
                guard.checkpoint();
                return in.read();
            }
        };
        if (alreadyStaged) {
            manifest.requireVerified(checked, declaredSize);
        } else {
            stageVerifiedArchive(checked, declaredSize);
        }

        Path volumes = privateDirectory.resolve("root-volumes");
        Files.createDirectories(volumes);
        StorageContract.StoragePreflight.checkCreationSpace(spaceChecker, volumes, rootVolumeBytes);
        guard.beforeCommit();
        Path volume = volumes.resolve(UUID.randomUUID() + ".raw");
        try {
            try (SeekableByteChannel channel = Files.newByteChannel(volume, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] creationSignature = GuestRuntimeProvisioner.ROOT_VOLUME_CREATION_SIGNATURE
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                if (rootVolumeBytes <= creationSignature.length) {
                    throw new IOException("root-volume-too-small-for-creation-signature");
                }
                channel.write(ByteBuffer.wrap(creationSignature));
                channel.position(rootVolumeBytes - 1L);
                channel.write(ByteBuffer.wrap(new byte[] {0}));
            }
            return controller.create(
                    new InstanceLifecycle.DistroReference(manifest.id(), manifest.version()),
                    volume,
                    hardwareConfig,
                    userConfig,
                    resolvedIdentity,
                    kernelProfile);
        } catch (IOException | RuntimeException | Error failure) {
            Files.deleteIfExists(volume);
            throw failure;
        }
    }

    private void stageVerifiedArchive(InputStream archive, long declaredSize) throws IOException {
        manifest.requireExpectedSize(declaredSize);
        Path inputs = privateDirectory.resolve("distro-inputs");
        Files.createDirectories(inputs);
        Path partial = Files.createTempFile(inputs, manifest.id() + "-", ".partial");
        try {
            try (OutputStream staged = Files.newOutputStream(partial, StandardOpenOption.WRITE);
                    InputStream tee = new FilterInputStream(archive) {
                        @Override
                        public int read() throws IOException {
                            int value = super.read();
                            if (value >= 0) staged.write(value);
                            return value;
                        }

                        @Override
                        public int read(byte[] bytes, int offset, int length) throws IOException {
                            int count = in.read(bytes, offset, length);
                            if (count > 0) staged.write(bytes, offset, count);
                            return count;
                        }
                    }) {
                manifest.requireVerified(tee, declaredSize);
            }
            Path verified = inputs.resolve(manifest.rootfsFileName());
            try {
                Files.move(partial, verified, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(partial, verified, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(partial);
        }
    }
}
