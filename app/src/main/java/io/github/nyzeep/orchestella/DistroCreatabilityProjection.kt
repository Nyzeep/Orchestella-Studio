package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale

/**
 * Single source of truth projecting distribution download status, input verification,
 * provisioning seed readiness, and strategy-scoped creatability (W3-02 / R-02).
 *
 * <p>Avoids silent fallback or divergent hardcoded file names: every entry reads directly
 * from [DistroCatalogRegistry], [UmlKernelAssets], [UmlRootfsProvisioner], and
 * [UmlDistroCapabilityCatalog].
 */
object DistroCreatabilityProjection {
    enum class VerificationState {
        DISABLED,
        NOT_STAGED,
        SIZE_MISMATCH,
        CHECKSUM_MISMATCH,
        UNEXTRACTED,
        VERIFIED_READY,
    }

    data class CreatableDistroStatus(
        val distroId: String,
        val version: String,
        val strategy: FullLinuxContract.ExecutionStrategy,
        val rootfsFileName: String,
        val expectedSha256: String,
        val expectedSizeBytes: Long,
        val verificationState: VerificationState,
        val creatable: Boolean,
        val missingRequirements: List<UmlDistroCapabilityCatalog.KernelRequirementGap>,
        val refusalReason: String?,
        val status: UmlDistroCapabilityCatalog.DistroProfileStatus =
            if (creatable) UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE
            else UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED,
        val codename: String? = null,
        val requiresLocalQaImport: Boolean = false,
    )

    @JvmStatic
    @JvmOverloads
    fun project(
        strategy: FullLinuxContract.ExecutionStrategy,
        filesDir: Path,
        isolatedQaEnabled: Boolean = BuildConfig.IS_ISOLATED_QA_BUILD,
        umlRootfsDownloadEnabled: Boolean = BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
        catalog: DistroCatalogRegistry = DistroCatalogRegistry.getInstance(),
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile =
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        hostPageSizeBytes: Int = StandaloneUmlPreflightProbe.detectHostPageSizeBytes(),
        publicUmlProfileAllowed: Boolean = defaultPublicProfileAllowed(kernelProfile),
        allowIsolated16kValidation: Boolean = false,
    ): List<CreatableDistroStatus> {
        if (strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            return projectForUml(
                filesDir,
                isolatedQaEnabled,
                umlRootfsDownloadEnabled,
                kernelProfile,
                hostPageSizeBytes,
                publicUmlProfileAllowed,
                allowIsolated16kValidation,
            )
        }
        return catalog.listAll().map { manifest ->
            val inputPath = filesDir.resolve("distro-inputs").resolve(manifest.rootfsFileName())
            val verification = verifyInputFile(inputPath, manifest.sizeBytes(), manifest.sha256())
            CreatableDistroStatus(
                distroId = manifest.id(),
                version = manifest.version(),
                strategy = strategy,
                rootfsFileName = manifest.rootfsFileName(),
                expectedSha256 = manifest.sha256(),
                expectedSizeBytes = manifest.sizeBytes(),
                verificationState = verification,
                creatable = true,
                missingRequirements = emptyList(),
                refusalReason = null,
            )
        }
    }

    @JvmStatic
    @JvmOverloads
    fun evaluateForStrategy(
        strategy: FullLinuxContract.ExecutionStrategy,
        distroId: String,
        filesDir: Path,
        isolatedQaEnabled: Boolean = BuildConfig.IS_ISOLATED_QA_BUILD,
        umlRootfsDownloadEnabled: Boolean = BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
        catalog: DistroCatalogRegistry = DistroCatalogRegistry.getInstance(),
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile =
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        hostPageSizeBytes: Int = StandaloneUmlPreflightProbe.detectHostPageSizeBytes(),
        publicUmlProfileAllowed: Boolean = defaultPublicProfileAllowed(kernelProfile),
        allowIsolated16kValidation: Boolean = false,
    ): CreatableDistroStatus {
        val normalized = distroId.trim().lowercase(Locale.ROOT)
        val entry = UmlDistroCapabilityCatalog.VersionedInstall.resolve(normalized, null)
        if (entry != null) {
            return evaluateForStrategy(
                strategy = strategy,
                distroId = entry.seed().id(),
                distroVersion = entry.seed().version(),
                filesDir = filesDir,
                isolatedQaEnabled = isolatedQaEnabled,
                umlRootfsDownloadEnabled = umlRootfsDownloadEnabled,
                catalog = catalog,
                kernelProfile = kernelProfile,
                hostPageSizeBytes = hostPageSizeBytes,
                publicUmlProfileAllowed = publicUmlProfileAllowed,
                allowIsolated16kValidation = allowIsolated16kValidation,
            )
        }
        val existing = project(
            strategy = strategy,
            filesDir = filesDir,
            isolatedQaEnabled = isolatedQaEnabled,
            umlRootfsDownloadEnabled = umlRootfsDownloadEnabled,
            catalog = catalog,
            kernelProfile = kernelProfile,
            hostPageSizeBytes = hostPageSizeBytes,
            publicUmlProfileAllowed = publicUmlProfileAllowed,
            allowIsolated16kValidation = allowIsolated16kValidation,
        ).firstOrNull { it.distroId == normalized }
        if (existing != null) {
            return existing
        }
        if (strategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            return CreatableDistroStatus(
                distroId = normalized,
                version = "unknown",
                strategy = strategy,
                rootfsFileName = "",
                expectedSha256 = "",
                expectedSizeBytes = -1L,
                verificationState = VerificationState.NOT_STAGED,
                creatable = false,
                missingRequirements = emptyList(),
                refusalReason = "Distro '$normalized' is not registered in DistroCatalogRegistry for strategy $strategy.",
            )
        }
        val catalogManifest = catalog.get(normalized)
        val umlVerdict = UmlDistroCapabilityCatalog.evaluate(
            normalized,
            kernelProfile,
        )
        val verificationState = if (catalogManifest != null) {
            verifyInputFile(
                filesDir.resolve("distro-inputs").resolve(catalogManifest.rootfsFileName()),
                catalogManifest.sizeBytes(),
                catalogManifest.sha256(),
            )
        } else {
            VerificationState.NOT_STAGED
        }
        val pageBucketAllowed = StandaloneUmlPreflightProbe.allowsHostPageSize(
            hostPageSizeBytes.toLong(),
            isolatedQaEnabled && allowIsolated16kValidation,
        )
        val channelAllowed = isolatedQaEnabled || publicUmlProfileAllowed
        val creatable = umlVerdict.isCreatable() && channelAllowed && pageBucketAllowed
        val refusalReason = when {
            !umlVerdict.isCreatable() -> umlVerdict.summary()
            !pageBucketAllowed -> pageSizeRefusal(hostPageSizeBytes)
            !channelAllowed -> "当前安装包未内置对应 UML 内核档位。"
            else -> null
        }
        return CreatableDistroStatus(
            distroId = umlVerdict.distroId(),
            version = catalogManifest?.version() ?: umlVerdict.version(),
            strategy = strategy,
            rootfsFileName = catalogManifest?.rootfsFileName() ?: umlVerdict.expectedFileName().orEmpty(),
            expectedSha256 = catalogManifest?.sha256() ?: umlVerdict.expectedSha256().orEmpty(),
            expectedSizeBytes = catalogManifest?.sizeBytes() ?: umlVerdict.expectedSizeBytes(),
            verificationState = verificationState,
            creatable = creatable,
            missingRequirements = umlVerdict.missingRequirements(),
            refusalReason = refusalReason,
            status = umlVerdict.status(),
            codename = if (umlVerdict.distroId() == "ubuntu") {
                runCatching { OfficialUbuntuCatalog.resolveCodename(catalogManifest?.version() ?: umlVerdict.version()) }
                    .getOrNull()
            } else null,
        )
    }

    /**
     * Evaluates an explicit {@code (distroId, distroVersion)} identity so pinned version
     * candidates (e.g. Ubuntu 26.04.1 {@code resolute}) never collide with legacy 24.04 ({@code noble}).
     */
    @JvmStatic
    @JvmOverloads
    fun evaluateForStrategy(
        strategy: FullLinuxContract.ExecutionStrategy,
        distroId: String,
        distroVersion: String?,
        filesDir: Path,
        isolatedQaEnabled: Boolean = BuildConfig.IS_ISOLATED_QA_BUILD,
        umlRootfsDownloadEnabled: Boolean = BuildConfig.UML_ROOTFS_DOWNLOAD_ENABLED,
        catalog: DistroCatalogRegistry = DistroCatalogRegistry.getInstance(),
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile =
            UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        hostPageSizeBytes: Int = StandaloneUmlPreflightProbe.detectHostPageSizeBytes(),
        publicUmlProfileAllowed: Boolean = defaultPublicProfileAllowed(kernelProfile),
        allowIsolated16kValidation: Boolean = false,
    ): CreatableDistroStatus {
        val normalized = distroId.trim().lowercase(Locale.ROOT)
        val entry = UmlDistroCapabilityCatalog.VersionedInstall.resolve(normalized, distroVersion)
        val strictVersion = strategy == FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL &&
            normalized in setOf("fedora", "fedora-45", "void")
        if (!strictVersion && entry == null && (distroVersion.isNullOrBlank() || distroVersion.equals("latest", ignoreCase = true)
                || (normalized == "ubuntu" && OfficialUbuntuCatalog.isLegacyUbuntu2404Version(distroVersion)))) {
            return evaluateForStrategy(
                strategy = strategy,
                distroId = normalized,
                filesDir = filesDir,
                isolatedQaEnabled = isolatedQaEnabled,
                umlRootfsDownloadEnabled = umlRootfsDownloadEnabled,
                catalog = catalog,
                kernelProfile = kernelProfile,
                hostPageSizeBytes = hostPageSizeBytes,
                publicUmlProfileAllowed = publicUmlProfileAllowed,
                allowIsolated16kValidation = allowIsolated16kValidation,
            )
        }
        if (strategy != FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL) {
            return CreatableDistroStatus(
                distroId = if (OfficialUbuntuCatalog.isUbuntu2604Selector(normalized)) "ubuntu" else normalized,
                version = distroVersion.orEmpty().ifBlank { "unknown" },
                strategy = strategy,
                rootfsFileName = "",
                expectedSha256 = "",
                expectedSizeBytes = -1L,
                verificationState = VerificationState.NOT_STAGED,
                creatable = false,
                missingRequirements = emptyList(),
                refusalReason = "Distro '$normalized' version '$distroVersion' is not registered in DistroCatalogRegistry for strategy $strategy.",
                status = UmlDistroCapabilityCatalog.DistroProfileStatus.REFUSED,
                codename = if (entry == UmlDistroCapabilityCatalog.VersionedInstall.RESOLUTE) OfficialUbuntuCatalog.UBUNTU_2604_CODENAME else null,
            )
        }
        val umlVerdict = UmlDistroCapabilityCatalog.evaluate(normalized, distroVersion, kernelProfile)
        val pageBucketAllowed = StandaloneUmlPreflightProbe.allowsHostPageSize(
            hostPageSizeBytes.toLong(),
            isolatedQaEnabled && allowIsolated16kValidation,
        )
        val hostAllowed = pageBucketAllowed && umlVerdict.allowsHostPageSize(hostPageSizeBytes)
        val qaAllowed = isolatedQaEnabled && hostAllowed && umlVerdict.canRunInQa(true)
        val verificationState = if (!qaAllowed && !umlVerdict.isCreatable()) {
            VerificationState.DISABLED
        } else if (!hostAllowed || (!isolatedQaEnabled && !publicUmlProfileAllowed)) {
            VerificationState.DISABLED
        } else {
            try {
                when (UmlKernelAssets.probeStagedDistroSeed(filesDir, umlVerdict).status()) {
                    UmlKernelAssets.StagedSeedStatus.VERIFIED -> VerificationState.VERIFIED_READY
                    UmlKernelAssets.StagedSeedStatus.SIZE_MISMATCH -> VerificationState.SIZE_MISMATCH
                    UmlKernelAssets.StagedSeedStatus.CHECKSUM_MISMATCH -> VerificationState.CHECKSUM_MISMATCH
                    UmlKernelAssets.StagedSeedStatus.NOT_STAGED -> VerificationState.NOT_STAGED
                }
            } catch (_: IOException) {
                VerificationState.NOT_STAGED
            }
        }
        val creatable = umlVerdict.isCreatable()
            && (isolatedQaEnabled || publicUmlProfileAllowed)
            && hostAllowed
        val refusalReason = when {
            !hostAllowed -> pageSizeRefusal(hostPageSizeBytes)
            !umlVerdict.isCreatable() -> umlVerdict.summary()
            !isolatedQaEnabled && !publicUmlProfileAllowed -> "当前安装包未内置对应 UML 内核档位。"
            else -> null
        }
        val resolvedCodename = if (umlVerdict.distroId() == "ubuntu") {
            runCatching { OfficialUbuntuCatalog.resolveCodename(umlVerdict.version()) }.getOrNull()
        } else null
        return CreatableDistroStatus(
            distroId = umlVerdict.distroId(),
            version = umlVerdict.version(),
            strategy = strategy,
            rootfsFileName = umlVerdict.expectedFileName().orEmpty(),
            expectedSha256 = umlVerdict.expectedSha256().orEmpty(),
            expectedSizeBytes = umlVerdict.expectedSizeBytes(),
            verificationState = verificationState,
            creatable = creatable,
            missingRequirements = umlVerdict.missingRequirements(),
            refusalReason = refusalReason,
            status = umlVerdict.status(),
            codename = resolvedCodename,
        )
    }

    private fun defaultPublicProfileAllowed(
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile,
    ): Boolean = when (kernelProfile) {
        UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64 -> BuildConfig.UML_BUNDLED_FAST_PROFILE
        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64 -> BuildConfig.UML_BUNDLED_FULL_PROFILE
    }

    private fun pageSizeRefusal(bytes: Int): String = when {
        bytes <= 0 -> "无法读取宿主页大小，暂不可用 UML，请使用 QEMU 兼容引擎。"
        bytes == 16384 -> "16 KB 宿主页尚未通过 UML 真机验证，请使用 QEMU 兼容引擎。"
        else -> "UML 不支持当前宿主页大小（${bytes} B），请使用 QEMU 兼容引擎。"
    }

    private fun projectForUml(
        filesDir: Path,
        isolatedQaEnabled: Boolean,
        umlRootfsDownloadEnabled: Boolean,
        kernelProfile: UmlDistroCapabilityCatalog.KernelProfile,
        hostPageSizeBytes: Int,
        publicUmlProfileAllowed: Boolean,
        allowIsolated16kValidation: Boolean,
    ): List<CreatableDistroStatus> {
        val pageBucketAllowed = StandaloneUmlPreflightProbe.allowsHostPageSize(
            hostPageSizeBytes.toLong(),
            isolatedQaEnabled && allowIsolated16kValidation,
        )
        val channelAllowed = isolatedQaEnabled || publicUmlProfileAllowed
        val alpineEntry = UmlKernelAssets.RootfsDownload.Entry.alpineMinirootfsAarch64()
        val alpineTar = filesDir
            .resolve(UmlRootfsProvisioner.UML_ROOTFS_DIR_NAME)
            .resolve(alpineEntry.fileName())
        fun alpineVerification(): VerificationState = if (!umlRootfsDownloadEnabled) {
            VerificationState.DISABLED
        } else {
            val readiness = try {
                UmlRootfsProvisioner.readiness(alpineEntry, filesDir, true)
            } catch (_: IOException) {
                UmlRootfsProvisioner.ReadinessReport.notReady()
            }
            if (readiness.ready()) {
                VerificationState.VERIFIED_READY
            } else {
                val fileCheck = verifyInputFile(
                    alpineTar,
                    alpineEntry.sizeBytes(),
                    alpineEntry.sha256Pin(),
                )
                if (fileCheck == VerificationState.VERIFIED_READY) {
                    VerificationState.UNEXTRACTED
                } else {
                    fileCheck
                }
            }
        }

        return UmlDistroCapabilityCatalog
            .listKnownForProfile(kernelProfile)
            .map { verdict ->
                val hostAllowed = pageBucketAllowed && verdict.allowsHostPageSize(hostPageSizeBytes)
                val isAlpine = verdict.distroId() == "alpine"
                val fileName = if (isAlpine) alpineEntry.fileName() else (verdict.expectedFileName() ?: "")
                val expectedSha = if (isAlpine) alpineEntry.sha256Pin() else (verdict.expectedSha256() ?: "")
                val expectedSize = if (isAlpine) alpineEntry.sizeBytes() else verdict.expectedSizeBytes()
                // A refused profile must not reread a potentially multi-hundred-MB
                // archive on every catalog refresh merely to show it as unavailable.
                val verificationState = if (!verdict.isCreatable() || !hostAllowed || !channelAllowed) {
                    VerificationState.DISABLED
                } else if (isAlpine) {
                    alpineVerification()
                } else {
                    try {
                        when (UmlKernelAssets.probeStagedDistroSeed(filesDir, verdict).status()) {
                            UmlKernelAssets.StagedSeedStatus.VERIFIED -> VerificationState.VERIFIED_READY
                            UmlKernelAssets.StagedSeedStatus.SIZE_MISMATCH -> VerificationState.SIZE_MISMATCH
                            UmlKernelAssets.StagedSeedStatus.CHECKSUM_MISMATCH -> VerificationState.CHECKSUM_MISMATCH
                            UmlKernelAssets.StagedSeedStatus.NOT_STAGED -> VerificationState.NOT_STAGED
                        }
                    } catch (_: IOException) {
                        VerificationState.NOT_STAGED
                    }
                }
                val creatable = verdict.isCreatable()
                    && channelAllowed
                    && hostAllowed
                    && (!isAlpine || umlRootfsDownloadEnabled)
                val refusalReason = when {
                    !verdict.isCreatable() -> verdict.summary()
                    !hostAllowed -> pageSizeRefusal(hostPageSizeBytes)
                    !channelAllowed -> "当前安装包未内置对应 UML 内核档位。"
                    isAlpine && !umlRootfsDownloadEnabled -> "UML rootfs provisioning is disabled by build flag."
                    else -> null
                }
                CreatableDistroStatus(
                    distroId = verdict.distroId(),
                    version = verdict.version(),
                    strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                    rootfsFileName = fileName,
                    expectedSha256 = expectedSha,
                    expectedSizeBytes = expectedSize,
                    verificationState = verificationState,
                    creatable = creatable,
                    missingRequirements = verdict.missingRequirements(),
                    refusalReason = refusalReason,
                    status = verdict.status(),
                    codename = if (verdict.distroId() == "ubuntu") {
                        runCatching { OfficialUbuntuCatalog.resolveCodename(verdict.version()) }.getOrNull()
                    } else null,
                )
            }
    }

    /** Read-only verification shared by the catalog, wizard and deployment admission display. */
    internal fun verifyInputFile(
        file: Path,
        expectedSizeBytes: Long,
        expectedSha256: String,
    ): VerificationState {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return VerificationState.NOT_STAGED
        }
        return try {
            if (expectedSizeBytes > 0L && Files.size(file) != expectedSizeBytes) {
                return VerificationState.SIZE_MISMATCH
            }
            val actualSha = UmlKernelAssets.sha256Hex(file.toFile())
            if (actualSha.equals(expectedSha256, ignoreCase = true)) {
                VerificationState.VERIFIED_READY
            } else {
                VerificationState.CHECKSUM_MISMATCH
            }
        } catch (_: IOException) {
            VerificationState.NOT_STAGED
        }
    }
}
