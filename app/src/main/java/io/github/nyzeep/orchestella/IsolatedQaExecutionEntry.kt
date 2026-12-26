package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract
import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.contract.StorageContract
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig
import io.github.nyzeep.orchestella.runtime.engineuml.GuestFeatureBundleExtractor
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroRuntimeProfile
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
import io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry
import io.github.nyzeep.orchestella.runtime.engineuml.UmlShellAssetUpgrader
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.function.BooleanSupplier
import java.util.function.IntSupplier

/**
 * Isolated QA entry point for explicit execution-strategy metadata creation,
 * distro capability gating, explicit root-volume replacement/migration, and
 * SAF archive round-trip verification (W3-00 / W3-02).
 *
 * <p>Ordinary builds leave [BuildConfig.IS_ISOLATED_QA_BUILD] as {@code false} and keep the
 * default instance creation flow untouched. Only builds explicitly assembled with
 * {@code -Porchestella.buildChannel=qa} may enter this seam.
 */
class IsolatedQaExecutionEntry @JvmOverloads constructor(
    private val qaChannelEnabled: BooleanSupplier = BooleanSupplier { BuildConfig.IS_ISOLATED_QA_BUILD },
    private val hostPageSizeBytes: IntSupplier = IntSupplier { StandaloneUmlPreflightProbe.detectHostPageSizeBytes() },
) {
    fun isEnabled(): Boolean = qaChannelEnabled.asBoolean

    @JvmOverloads
    @Throws(IOException::class)
    fun createInstance(
        controller: InstanceLifecycle.Controller,
        distro: InstanceLifecycle.DistroReference,
        rootVolume: Path,
        hardwareConfig: VmHardwareConfig,
        userConfig: InstanceUserConfig,
        strategy: FullLinuxContract.ExecutionStrategy,
        volumeFormat: StorageContract.RootVolumeFormat = StorageContract.RootVolumeFormat.RAW_SPARSE,
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile =
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
    ): InstanceLifecycle.Instance {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        val profileId = if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            UmlDistroCapabilityCatalog.requireCreatable(distro.id(), kernelProfile)
            io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
                .descriptorFor(kernelProfile)
                .profileId()
        } else {
            null
        }
        val identity = ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
            strategy,
            volumeFormat,
        )
        return controller.create(distro, rootVolume, hardwareConfig, userConfig, identity, profileId)
    }

    /**
     * Ensures one persistent Debian 13 (trixie) instance bound to [KernelProfile.FULL_SMP_ARM64]
     * with the W02·03 QA baseline (2 vCPU, 1024 MiB RAM, 4 GiB sparse ext4). W02·03 device
     * evidence: the fixed full-smp payload cannot run a working userspace at ncpus=1 (the
     * systemd boot hangs), and the pre-W02·03 "1 vCPU" runs actually brought up every
     * host-default CPU, so the honest working floor is the 2-vCPU minimum.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun ensurePersistentDebianInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String? = null,
        ramMegabytes: Int = DEFAULT_DEBIAN_RAM_MB,
        diskCapacityBytes: Long = DEFAULT_DEBIAN_DISK_BYTES,
        hostname: String = DEFAULT_DEBIAN_QA_HOSTNAME,
        cpuCores: Int = DEFAULT_DEBIAN_CPU_CORES,
    ): InstanceLifecycle.Instance = ensurePersistentUmlInstance(
        store = store,
        controller = controller,
        qaRootsDir = qaRootsDir,
        requestedId = requestedId,
        distroId = "debian",
        profile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        ramMegabytes = ramMegabytes,
        diskCapacityBytes = diskCapacityBytes,
        hostname = hostname,
        cpuCores = cpuCores,
    )

    /**
     * Ensures one persistent Ubuntu 24.04 LTS (noble) instance bound to [KernelProfile.FULL_SMP_ARM64]
     * with the >= 2-vCPU UML baseline.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun ensurePersistentUbuntuInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String? = null,
        ramMegabytes: Int = DEFAULT_DEBIAN_RAM_MB,
        diskCapacityBytes: Long = DEFAULT_DEBIAN_DISK_BYTES,
        hostname: String = DEFAULT_UBUNTU_QA_HOSTNAME,
        cpuCores: Int = DEFAULT_DEBIAN_CPU_CORES,
    ): InstanceLifecycle.Instance = ensurePersistentUmlInstance(
        store = store,
        controller = controller,
        qaRootsDir = qaRootsDir,
        requestedId = requestedId,
        distroId = "ubuntu",
        profile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        ramMegabytes = ramMegabytes,
        diskCapacityBytes = diskCapacityBytes,
        hostname = hostname,
        cpuCores = cpuCores,
    )

    /**
     * Ensures one isolated QA Alpine instance configured with [FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL]
     * and [StorageContract.RootVolumeFormat.RAW_SPARSE] exists and is ready to launch.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun ensureEphemeralAlpineInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String? = null,
    ): InstanceLifecycle.Instance = ensurePersistentAlpineInstance(
        store = store,
        controller = controller,
        qaRootsDir = qaRootsDir,
        requestedId = requestedId,
    )

    /**
     * Ensures one persistent per-instance UML Alpine entry backed by its own {@code rootVolume}
     * path under {@code qaRootsDir}. Refuses unverified/incompatible distros fail-closed via
     * [UmlDistroCapabilityCatalog.requireCreatable].
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun ensurePersistentAlpineInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String? = null,
        distroId: String = "alpine",
    ): InstanceLifecycle.Instance = ensurePersistentUmlInstance(
        store = store,
        controller = controller,
        qaRootsDir = qaRootsDir,
        requestedId = requestedId,
        distroId = distroId,
        profile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        ramMegabytes = 512,
        diskCapacityBytes = StorageContract.DEFAULT_ROOT_VOLUME_BYTES,
        hostname = DEFAULT_QA_HOSTNAME,
    )

    /**
     * Ensures one persistent per-instance UML Alpine entry on the {@code full-smp-arm64} profile
     * (W02·06: requires at least 2 vCPU per W02·03 {@code MIN_SMP_VCPUS} contract).
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun ensurePersistentAlpineFullInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String? = null,
        cpuCores: Int = 2,
    ): InstanceLifecycle.Instance = ensurePersistentUmlInstance(
        store = store,
        controller = controller,
        qaRootsDir = qaRootsDir,
        requestedId = requestedId,
        distroId = "alpine",
        profile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        ramMegabytes = 512,
        diskCapacityBytes = StorageContract.DEFAULT_ROOT_VOLUME_BYTES,
        hostname = "qa-uml-alpine-full",
        cpuCores = cpuCores,
    )

    private fun ensurePersistentUmlInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        requestedId: String?,
        distroId: String,
        profile: UmlDistroCapabilityCatalog.KernelProfile,
        ramMegabytes: Int,
        diskCapacityBytes: Long,
        hostname: String,
        cpuCores: Int = 1,
    ): InstanceLifecycle.Instance {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        val expectedProfileId = io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
            .descriptorFor(profile)
            .profileId()
        val gateVerdict = UmlDistroCapabilityCatalog.requireCreatable(distroId, profile)
        val projection = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = distroId,
            filesDir = qaRootsDir.parent ?: qaRootsDir,
            isolatedQaEnabled = isEnabled(),
            umlRootfsDownloadEnabled = BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
            kernelProfile = profile,
            hostPageSizeBytes = hostPageSizeBytes.asInt,
            allowIsolated16kValidation = true,
        )
        check(projection.creatable) {
            projection.refusalReason ?: "Distro $distroId is not creatable for $expectedProfileId"
        }
        if (!requestedId.isNullOrBlank()) {
            val existing = store.load(requestedId)
            require(
                existing.executionIdentity().strategy().strategy() ==
                    FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                    matchesExpectedProfile(existing.kernelProfile(), profile, expectedProfileId),
            ) {
                "Requested instance $requestedId is not bound to $expectedProfileId"
            }
            if (existing.state() == InstanceLifecycle.State.CREATED) {
                controller.beginProvisioning(existing.id())
                return controller.completeProvisioning(existing.id())
            }
            return existing
        }
        val reusable = store.list().firstOrNull { candidate ->
            candidate.executionIdentity().strategy().strategy() ==
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
                matchesExpectedProfile(candidate.kernelProfile(), profile, expectedProfileId) &&
                candidate.distro().id() == gateVerdict.distroId() &&
                hostname == candidate.hostname()
        }
        if (reusable != null) {
            if (reusable.rootVolume() != null
                && reusable.provisioningEvidence() == null
                && Files.notExists(reusable.rootVolume())
            ) {
                reusable.rootVolume().parent?.let { Files.createDirectories(it) }
                Files.createFile(reusable.rootVolume())
            }
            if (reusable.state() == InstanceLifecycle.State.CREATED) {
                controller.beginProvisioning(reusable.id())
                return controller.completeProvisioning(reusable.id())
            }
            return reusable
        }
        Files.createDirectories(qaRootsDir)
        val rootVolume = qaRootsDir.resolve("qa-uml-${gateVerdict.distroId()}-${UUID.randomUUID()}.raw")
        if (Files.notExists(rootVolume)) {
            Files.createFile(rootVolume)
        }
        val created = createInstance(
            controller = controller,
            distro = InstanceLifecycle.DistroReference(gateVerdict.distroId(), gateVerdict.version()),
            rootVolume = rootVolume,
            hardwareConfig = VmHardwareConfig.builder()
                .cpuCores(cpuCores)
                .ramMegabytes(ramMegabytes)
                .diskCapacityBytes(diskCapacityBytes)
                .build(),
            userConfig = InstanceUserConfig(
                InstanceUserConfig.DEFAULT_ROOT_USER,
                "orchestellaqa",
                false,
                hostname,
            ),
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            volumeFormat = StorageContract.RootVolumeFormat.RAW_SPARSE,
            kernelProfile = profile,
        )
        controller.beginProvisioning(created.id())
        return controller.completeProvisioning(created.id())
    }

    private fun matchesExpectedProfile(
        candidateProfile: String?,
        profile: UmlDistroCapabilityCatalog.KernelProfile,
        expectedProfileId: String,
    ): Boolean = if (profile == UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64) {
        candidateProfile.isNullOrBlank() || expectedProfileId == candidateProfile
    } else {
        expectedProfileId == candidateProfile
    }

    /**
     * Creates an independent standalone UML instance with its own root volume, hostname, and RAM
     * budget for multi-instance QA verification without reusing prior QA instances.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun createStandaloneUmlInstance(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        qaRootsDir: Path,
        hostname: String,
        ramMegabytes: Int = 512,
        distroId: String = "alpine",
    ): InstanceLifecycle.Instance {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        val gateVerdict = UmlDistroCapabilityCatalog.requireCreatable(
            distroId,
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        )
        val projection = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = distroId,
            filesDir = qaRootsDir.parent ?: qaRootsDir,
            isolatedQaEnabled = isEnabled(),
            umlRootfsDownloadEnabled = BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
            hostPageSizeBytes = hostPageSizeBytes.asInt,
            allowIsolated16kValidation = true,
        )
        check(projection.creatable) {
            projection.refusalReason ?: "Distro $distroId is not creatable for USER_MODE_KERNEL"
        }
        Files.createDirectories(qaRootsDir)
        val rootVolume = qaRootsDir.resolve("qa-uml-${gateVerdict.distroId()}-${UUID.randomUUID()}.raw")
        if (Files.notExists(rootVolume)) {
            Files.createFile(rootVolume)
        }
        val created = createInstance(
            controller = controller,
            distro = InstanceLifecycle.DistroReference(gateVerdict.distroId(), gateVerdict.version()),
            rootVolume = rootVolume,
            hardwareConfig = VmHardwareConfig.builder()
                .cpuCores(1)
                .ramMegabytes(ramMegabytes)
                .diskCapacityBytes(StorageContract.DEFAULT_ROOT_VOLUME_BYTES)
                .build(),
            userConfig = InstanceUserConfig(
                InstanceUserConfig.DEFAULT_ROOT_USER,
                "orchestellaqa",
                false,
                hostname,
            ),
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            volumeFormat = StorageContract.RootVolumeFormat.RAW_SPARSE,
        )
        controller.beginProvisioning(created.id())
        return controller.completeProvisioning(created.id())
    }

    /**
     * Explicit root-volume replacement / migration entry (W3-02 / R-02).
     * Never called implicitly on ordinary launches; preserves the old volume if provisioning fails.
     */
    @Throws(IOException::class)
    fun replaceInstanceRootVolumeExplicitly(
        store: InstanceLifecycle.Store,
        controller: InstanceLifecycle.Controller,
        provisioner: UmlInstanceRootfsProvisioner,
        reservationRegistry: UmlRootReservationRegistry,
        instanceId: String,
        seedInput: UmlInstanceRootfsProvisioner.SeedInput,
        migrationReason: String,
        kernelPath: String,
        stubExePath: String,
        runtimeDir: Path,
    ): UmlInstanceRootfsProvisioner.ProvisionReceipt {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        val initial = store.load(instanceId)
        val generation = "migrate-${UUID.randomUUID()}"
        val reservation = reservationRegistry.acquire(initial.rootVolume(), instanceId, generation)
        var retainReservation = false
        try {
            val instance = synchronized(store.stateMonitor()) {
                val locked = store.load(instanceId)
                require(locked.rootVolume() == initial.rootVolume()) {
                    "Root volume path changed while acquiring lock for $instanceId"
                }
                require(
                    locked.executionIdentity().strategy().strategy() ==
                        FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                ) {
                    "Instance $instanceId is not configured for USER_MODE_KERNEL"
                }
                check(
                    locked.state() == InstanceLifecycle.State.STOPPED ||
                        locked.state() == InstanceLifecycle.State.CREATED,
                ) {
                    "Cannot replace root volume while instance $instanceId is in state ${locked.state()}"
                }
                locked
            }
            val profile = if (instance.kernelProfile().isNullOrBlank()) {
                UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
            } else {
                io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
                    .fromProfileId(instance.kernelProfile())
            }
            val provisionTimeoutMs = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                instance.distro().id(),
                instance.distro().version(),
                profile,
            ).provisionTimeoutMs()
            val request = UmlInstanceRootfsProvisioner.ProvisionRequest(
                instanceId,
                generation,
                instance.rootVolume(),
                instance.hardwareConfig().diskCapacityBytes(),
                instance.hostname(),
                seedInput,
                UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT,
                migrationReason,
                kernelPath,
                stubExePath,
                runtimeDir,
                store.stateMonitor(),
                { _, _ -> true },
                { receipt ->
                    controller.recordProvisioning(
                        instanceId,
                        InstanceLifecycle.ProvisioningEvidence(
                            InstanceLifecycle.PROVISIONING_MARKER_VERSION,
                            receipt.rootfsSha256(),
                            receipt.provisionedAtMillis(),
                        ),
                    )
                },
                provisionTimeoutMs,
                1_000L,
                2_000L,
                2_000L,
                profile,
            )
            return provisioner.provisionWithHeldReservation(request, reservation)
        } catch (failure: UmlInstanceRootfsProvisioner.ProvisionException) {
            if (UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED == failure.reason()) {
                retainReservation = true
            }
            throw failure
        } finally {
            if (!retainReservation) {
                reservationRegistry.release(reservation)
            }
        }
    }

    companion object {
        @JvmField
        val DEFAULT_QA_HOSTNAME: String = UmlInstanceLauncher.DEFAULT_QA_HOSTNAME
        @JvmField
        val DEFAULT_DEBIAN_QA_HOSTNAME: String = UmlInstanceLauncher.DEFAULT_DEBIAN_QA_HOSTNAME
        @JvmField
        val DEFAULT_UBUNTU_QA_HOSTNAME: String = UmlInstanceLauncher.DEFAULT_UBUNTU_QA_HOSTNAME
        const val DEFAULT_DEBIAN_RAM_MB: Int = 1024

        /**
         * W02·03: the full-smp payload needs >= 2 vCPUs for a working userspace boot
         * (ncpus=1 hangs systemd), so the QA Debian baseline moves to the honest 2-vCPU
         * minimum; single-vCPU guests belong to the fast-up profile.
         */
        const val DEFAULT_DEBIAN_CPU_CORES: Int = 2
        const val DEFAULT_DEBIAN_DISK_BYTES: Long = 4L * 1024L * 1024L * 1024L
    }

    @Throws(IOException::class)
    fun roundTripViaArchive(
        controller: InstanceLifecycle.Controller,
        sourceInstanceId: String,
        targetRootVolume: Path,
        importedInstanceId: String? = null,
    ): InstanceLifecycle.Instance {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        val archiveOut = ByteArrayOutputStream()
        val exported = controller.exportToArchive(sourceInstanceId, archiveOut)
        val restored = controller.importFromArchive(
            ByteArrayInputStream(archiveOut.toByteArray()),
            targetRootVolume,
            importedInstanceId,
        )
        check(restored.executionIdentity() == exported.executionIdentity()) {
            "SAF archive round-trip altered execution identity: expected=${exported.executionIdentity()}, actual=${restored.executionIdentity()}"
        }
        check(restored.kernelProfile() == exported.kernelProfile()) {
            "SAF archive round-trip altered kernel profile: expected=${exported.kernelProfile()}, actual=${restored.kernelProfile()}"
        }
        return restored
    }

    /**
     * Explicit QA kernel-profile payload selector for W01-02 / W01-03 handoff.
     * Verifies the requested profile's kernel, relinked stub, and manifest pins
     * without falling back across profiles.
     */
    @JvmOverloads
    fun selectKernelPayload(
        profile: UmlDistroCapabilityCatalog.KernelProfile,
        nativeLibraryDir: File,
        inApkManifestDigests: Map<String, String>,
        expectedPins: Map<String, String> = when (profile) {
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64 -> UmlKernelAssets.FastProfile.packagedPins()
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64 -> UmlKernelAssets.FullProfile.packagedPins()
        },
    ): UmlKernelAssets.ProfileVerificationResult {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        return UmlKernelAssets.verifyProfilePayload(
            profile,
            nativeLibraryDir,
            inApkManifestDigests,
            expectedPins,
        )
    }

    /**
     * Builds an explicit, recoverable component upgrade plan for an existing native-systemd UML
     * instance without touching `/home` or `/etc/orchestella/instance-user` (W02·04).
     */
    @JvmOverloads
    fun buildGuestComponentUpgradePlan(
        instance: InstanceLifecycle.Instance,
        featureBundle: GuestFeatureBundleExtractor.Bundle,
        includeGuestAgent: Boolean = false,
        mountRoot: String = "/mnt/target",
    ): UmlGuestComponentUpgrader.UpgradePlan {
        val runtimeProfile = requireNativeSystemdUmlProfile(instance)
        return UmlGuestComponentUpgrader.buildUpgradePlan(
            runtimeProfile,
            featureBundle,
            includeGuestAgent,
            mountRoot,
        )
    }

    /**
     * Applies an explicit, atomic, rollback-safe component upgrade onto a mounted rootfs directory
     * of a native-systemd UML instance while preserving ordinary-user home and identity files.
     */
    @JvmOverloads
    @Throws(IOException::class)
    fun applyGuestComponentUpgrade(
        instance: InstanceLifecycle.Instance,
        mountedRoot: Path,
        featureBundle: GuestFeatureBundleExtractor.Bundle,
        guestAgentBinary: ByteArray? = null,
    ): UmlShellAssetUpgrader.RefreshResult {
        val runtimeProfile = requireNativeSystemdUmlProfile(instance)
        UmlGuestComponentUpgrader.applyToMountedRoot(
            mountedRoot,
            runtimeProfile,
            featureBundle,
            guestAgentBinary,
        )
        // W03-01: the same explicit upgrade pass also re-applies the managed shell bundle, so a
        // volume provisioned before the modern prompt existed picks it up without ever touching
        // /root/.bashrc, /home/** or any user-authored file.
        return UmlShellAssetUpgrader.applyToMountedRoot(mountedRoot)
    }

    private fun requireNativeSystemdUmlProfile(
        instance: InstanceLifecycle.Instance,
    ): UmlDistroRuntimeProfile {
        check(isEnabled()) {
            "Isolated QA execution entry is disabled outside QA builds (buildChannel=${BuildConfig.BUILD_CHANNEL})"
        }
        check(instance.executionIdentity().strategy().strategy() == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            "Guest component upgrade requires USER_MODE_KERNEL strategy, got ${instance.executionIdentity().strategy().strategy()}"
        }
        val kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.values().firstOrNull { candidate ->
            io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract
                .descriptorFor(candidate)
                .profileId() == instance.kernelProfile()
        } ?: throw IllegalStateException("Missing kernelProfile on UML instance ${instance.id()}")
        val runtimeProfile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
            instance.distro().id(), instance.distro().version(), kernelProfile,
        )
        check(runtimeProfile.usesNativeSystemdInit()) {
            "Guest component upgrade requires native-systemd UML runtime profile, got ${instance.distro().id()}"
        }
        return runtimeProfile
    }
}
