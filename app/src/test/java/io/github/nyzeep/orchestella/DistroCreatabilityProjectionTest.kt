package io.github.nyzeep.orchestella

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract
import io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry
import io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class DistroCreatabilityProjectionTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun umlStrategyAllowsOnlyGatePassingAlpineAndRefusesDebianAndArchWithExactGaps() {
        val filesDir = tempFolder.newFolder("files").toPath()
        val entries = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
        )

        val alpine = entries.first { it.distroId == "alpine" }
        assertTrue(alpine.creatable)
        assertEquals(UmlKernelAssets.FastProfile.ROOTFS_TAR, alpine.rootfsFileName)
        assertEquals(
            UmlKernelAssets.FastProfile.pins()[UmlKernelAssets.FastProfile.ROOTFS_TAR],
            alpine.expectedSha256,
        )
        assertEquals(UmlKernelAssets.FastProfile.ROOTFS_TAR_SIZE_BYTES, alpine.expectedSizeBytes)
        assertEquals(
            DistroCreatabilityProjection.VerificationState.NOT_STAGED,
            alpine.verificationState,
        )

        val debian = entries.first { it.distroId == "debian" }
        assertFalse(debian.creatable)
        assertEquals("debian-13-rootfs.tar.xz", debian.rootfsFileName)
        assertTrue(
            debian.missingRequirements.contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS,
            ),
        )
        assertTrue(
            debian.missingRequirements.contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
            ),
        )

        val arch = entries.first { it.distroId == "arch" }
        assertFalse(arch.creatable)
        assertEquals("ArchLinuxARM-aarch64-latest.tar.gz", arch.rootfsFileName)
        assertTrue(
            arch.missingRequirements.contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_LANDLOCK,
            ),
        )

        // 4 KB public build admits verified Alpine on fast-up-arm64 when bundled;
        // 16 KB host bucket and unbundled public builds stay fail-closed.
        val public4kAlpine = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = true,
        ).first { it.distroId == "alpine" }
        assertTrue(public4kAlpine.creatable)

        val public16kAlpine = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            hostPageSizeBytes = 16384,
            publicUmlProfileAllowed = true,
        ).first { it.distroId == "alpine" }
        assertFalse(public16kAlpine.creatable)
        assertTrue(public16kAlpine.refusalReason?.contains("16 KB") == true)

        val unbundledPublicAlpine = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = false,
        ).first { it.distroId == "alpine" }
        assertFalse(unbundledPublicAlpine.creatable)
    }

    @Test
    fun unknownUmlHostIsBlockedWithoutAffectingQemuCatalog() {
        val filesDir = tempFolder.newFolder("unknown-host").toPath()
        for (isolatedQa in listOf(false, true)) {
            for ((distro, profile) in listOf(
                "alpine" to UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                "debian" to UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            )) {
                val status = DistroCreatabilityProjection.evaluateForStrategy(
                    strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                    distroId = distro,
                    filesDir = filesDir,
                    isolatedQaEnabled = isolatedQa,
                    umlRootfsDownloadEnabled = true,
                    kernelProfile = profile,
                    hostPageSizeBytes = -1,
                    publicUmlProfileAllowed = true,
                )
                assertFalse(status.creatable)
                assertTrue(status.refusalReason!!.contains("无法读取宿主页大小"))
            }
            assertTrue(DistroCreatabilityProjection.evaluateForStrategy(
                strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                distroId = "debian",
                filesDir = filesDir,
                isolatedQaEnabled = isolatedQa,
                hostPageSizeBytes = -1,
            ).creatable)
        }
    }

    @Test
    fun unverified16kRequiresDedicatedIsolatedValidationNotCatalogCreation() {
        val filesDir = tempFolder.newFolder("isolated-16k").toPath()
        fun alpine(isolatedQa: Boolean, dedicatedValidation: Boolean) =
            DistroCreatabilityProjection.evaluateForStrategy(
                strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                distroId = "alpine",
                filesDir = filesDir,
                isolatedQaEnabled = isolatedQa,
                umlRootfsDownloadEnabled = true,
                hostPageSizeBytes = 16384,
                publicUmlProfileAllowed = true,
                allowIsolated16kValidation = dedicatedValidation,
            )
        val catalog = alpine(isolatedQa = true, dedicatedValidation = false)
        assertFalse(catalog.creatable)
        assertTrue(catalog.refusalReason!!.contains("16 KB"))
        assertFalse(alpine(isolatedQa = false, dedicatedValidation = true).creatable)
        assertTrue(alpine(isolatedQa = true, dedicatedValidation = true).creatable)
    }

    @Test
    fun softwareAndHardwareStrategiesProjectAllSevenCatalogDistrosWithDownloadVerification() {
        val filesDir = tempFolder.newFolder("qemu-files").toPath()
        val inputsDir = Files.createDirectories(filesDir.resolve("distro-inputs"))
        val ubuntuManifest = DistroCatalogRegistry.getInstance().require("ubuntu")
        Files.write(inputsDir.resolve(ubuntuManifest.rootfsFileName()), byteArrayOf(1, 2, 3))

        val entries = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
        )

        assertEquals(7, entries.size)
        assertTrue(entries.all { it.creatable })
        val ubuntu = entries.first { it.distroId == "ubuntu" }
        assertEquals(
            DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH,
            ubuntu.verificationState,
        )
        assertEquals(ubuntuManifest.sha256(), ubuntu.expectedSha256)
    }

    @Test
    fun enforcesSingleSourcePinsAndDownloadDisableAndStrategyFallbackBoundaries() {
        val filesDir = tempFolder.newFolder("single-source").toPath()

        // 1. Download flag disabled blocks USER_MODE_KERNEL Alpine creation.
        val downloadDisabled = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "alpine",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = false,
        )
        assertFalse(downloadDisabled.creatable)
        assertEquals(
            DistroCreatabilityProjection.VerificationState.DISABLED,
            downloadDisabled.verificationState,
        )
        assertTrue(downloadDisabled.refusalReason?.contains("disabled") == true)

        // 2. Fedora now has a UML full-profile QA candidate, so USER_MODE_KERNEL must project the
        //    45 seed instead of the registry's 43 QEMU base and must still refuse the fast profile.
        val fedoraSeed = io.github.nyzeep.orchestella.runtime.distro.OfficialFedoraCatalog.fedoraUmlFull()
        val fedoraFast = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "fedora",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
        )
        assertFalse(fedoraFast.creatable)
        assertEquals("45", fedoraFast.version)
        assertEquals(fedoraSeed.rootfsFileName(), fedoraFast.rootfsFileName)
        assertEquals(fedoraSeed.sha256(), fedoraFast.expectedSha256)
        assertEquals(fedoraSeed.sizeBytes(), fedoraFast.expectedSizeBytes)
        assertTrue(
            fedoraFast.missingRequirements.containsAll(
                listOf(
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS,
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX,
                ),
            ),
        )

        val fedoraFull = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "fedora",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertTrue(fedoraFull.creatable)
        assertEquals("45", fedoraFull.version)
        assertEquals(fedoraSeed.rootfsFileName(), fedoraFull.rootfsFileName)
        assertEquals(fedoraSeed.sha256(), fedoraFull.expectedSha256)
        assertTrue(
            fedoraFull.missingRequirements.contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX,
            ),
        )
        assertEquals(
            listOf("https://github.com/Nyzeep/Orchestella-Studio/releases/download/distro-catalog-v1/Fedora-45-1.4-aarch64-uml-rootfs.tar.gz"),
            DistroMirrorCatalog.mirrorsFor(fedoraSeed),
        )

        // 3. openSUSE now has a UML full-profile QA candidate (Leap 16.1), so USER_MODE_KERNEL
        //    must project the 16.1 seed and refuse the fast profile, while SOFTWARE_VIRTUALIZATION
        //    keeps the Leap 15.6 base.
        val opensuseSeed = io.github.nyzeep.orchestella.runtime.distro.OfficialOpenSuseCatalog.opensuseUmlFull()
        val opensuseFast = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "opensuse",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        )
        assertFalse(opensuseFast.creatable)
        assertEquals("16.1", opensuseFast.version)
        assertEquals(opensuseSeed.rootfsFileName(), opensuseFast.rootfsFileName)
        assertEquals(opensuseSeed.sha256(), opensuseFast.expectedSha256)
        assertEquals(opensuseSeed.sizeBytes(), opensuseFast.expectedSizeBytes)
        assertTrue(
            opensuseFast.missingRequirements.containsAll(
                listOf(
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS,
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_BUSYBOX_INIT_CONTRACT,
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX,
                ),
            ),
        )

        val opensuseFullVerdict = UmlDistroCapabilityCatalog.evaluate(
            "opensuse",
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(
            UmlDistroCapabilityCatalog.DistroProfileStatus.QA_CANDIDATE,
            opensuseFullVerdict.status(),
        )
        assertEquals(4096, opensuseFullVerdict.requiredHostPageSizeBytes())
        val opensuseFull = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "opensuse",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertFalse(opensuseFull.creatable)
        assertEquals("16.1", opensuseFull.version)
        assertEquals(opensuseSeed.rootfsFileName(), opensuseFull.rootfsFileName)
        assertEquals(opensuseSeed.sha256(), opensuseFull.expectedSha256)
        assertEquals(opensuseSeed.sizeBytes(), opensuseFull.expectedSizeBytes)
        assertTrue(
            opensuseFull.missingRequirements.containsAll(
                listOf(
                    UmlDistroCapabilityCatalog.KernelRequirementGap.UNVERIFIED_ON_PROFILE,
                    UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_SECURITY_SELINUX,
                ),
            ),
        )

        val opensuseManifest = DistroCatalogRegistry.getInstance().require("opensuse")
        val opensuseUnderQemu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            distroId = "opensuse",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
        )
        assertTrue(opensuseUnderQemu.creatable)
        assertEquals("15.6", opensuseUnderQemu.version)
        assertEquals(opensuseManifest.rootfsFileName(), opensuseUnderQemu.rootfsFileName)
        assertEquals(opensuseManifest.sha256(), opensuseUnderQemu.expectedSha256)
        assertEquals(opensuseManifest.sizeBytes(), opensuseUnderQemu.expectedSizeBytes)

        // 4. Unregistered Alpine under SOFTWARE_VIRTUALIZATION fails closed without leaking UML summary.
        val alpineUnderQemu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            distroId = "alpine",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
        )
        assertFalse(alpineUnderQemu.creatable)
        assertEquals("", alpineUnderQemu.rootfsFileName)
        assertTrue(alpineUnderQemu.refusalReason?.contains("DistroCatalogRegistry") == true)

        // 5. Single-source pin consistency across UmlDistroCapabilityCatalog, UmlKernelAssets, and DistroCatalogRegistry.
        val profile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64
        val alpineVerdict = UmlDistroCapabilityCatalog.evaluate("alpine", profile)
        assertEquals(UmlKernelAssets.FastProfile.ROOTFS_TAR, alpineVerdict.expectedFileName())
        assertEquals(
            UmlKernelAssets.FastProfile.pins()[UmlKernelAssets.FastProfile.ROOTFS_TAR],
            alpineVerdict.expectedSha256(),
        )
        assertEquals(UmlKernelAssets.FastProfile.ROOTFS_TAR_SIZE_BYTES, alpineVerdict.expectedSizeBytes())

        for (distroId in listOf("debian", "arch")) {
            val manifest = DistroCatalogRegistry.getInstance().require(distroId)
            val verdict = UmlDistroCapabilityCatalog.evaluate(distroId, profile)
            assertEquals(manifest.rootfsFileName(), verdict.expectedFileName())
            assertEquals(manifest.sha256(), verdict.expectedSha256())
            assertEquals(manifest.sizeBytes(), verdict.expectedSizeBytes())
        }
        val ubuntuUmlManifest = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntuUmlFull()
        val ubuntuFullVerdict = UmlDistroCapabilityCatalog.evaluate(
            "ubuntu",
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(ubuntuUmlManifest.rootfsFileName(), ubuntuFullVerdict.expectedFileName())
        assertEquals(ubuntuUmlManifest.sha256(), ubuntuFullVerdict.expectedSha256())
        assertEquals(ubuntuUmlManifest.sizeBytes(), ubuntuFullVerdict.expectedSizeBytes())
    }

    @Test
    fun fullSmpProfileProjectsUbuntu2404AsCreatableWhileKeepingFastProfileAndQemuBaseIntact() {
        val filesDir = tempFolder.newFolder("ubuntu-full-profile").toPath()
        val fastUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        )
        assertFalse(fastUbuntu.creatable)
        assertTrue(
            fastUbuntu.missingRequirements.contains(
                UmlDistroCapabilityCatalog.KernelRequirementGap.MISSING_CGROUP_PIDS,
            ),
        )

        val fullUbuntu = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        ).first { it.distroId == "ubuntu" }
        val ubuntuUmlManifest = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntuUmlFull()
        assertTrue(fullUbuntu.creatable)
        assertEquals("24.04", fullUbuntu.version)
        assertEquals(ubuntuUmlManifest.rootfsFileName(), fullUbuntu.rootfsFileName)
        assertEquals(ubuntuUmlManifest.sha256(), fullUbuntu.expectedSha256)
        assertEquals(ubuntuUmlManifest.sizeBytes(), fullUbuntu.expectedSizeBytes)
        assertTrue(fullUbuntu.missingRequirements.isEmpty())
        assertEquals(DistroCreatabilityProjection.VerificationState.NOT_STAGED, fullUbuntu.verificationState)

        val publicBundled4kFullUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = true,
        )
        assertTrue(publicBundled4kFullUbuntu.creatable)

        val public16kFullUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 16384,
            publicUmlProfileAllowed = true,
        )
        assertFalse(public16kFullUbuntu.creatable)
        assertTrue(public16kFullUbuntu.refusalReason?.contains("16 KB") == true)

        val publicUnbundledFullUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = false,
        )
        assertFalse(publicUnbundledFullUbuntu.creatable)

        val inputsDir = Files.createDirectories(filesDir.resolve("distro-inputs"))
        Files.write(inputsDir.resolve(ubuntuUmlManifest.rootfsFileName()), byteArrayOf(1, 2, 3))
        val badUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH, badUbuntu.verificationState)

        val qemuUbuntu = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
        )
        val qemuBase = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu()
        assertTrue(qemuUbuntu.creatable)
        assertEquals(qemuBase.rootfsFileName(), qemuUbuntu.rootfsFileName)
        assertEquals(qemuBase.sha256(), qemuUbuntu.expectedSha256)
        assertEquals(qemuBase.sizeBytes(), qemuUbuntu.expectedSizeBytes)
    }

    @Test
    fun wizardResolveEffectiveManifestSplitsUbuntuUmlFullFromQemuBase() {
        val baseline = FullLinuxContract.CapabilityMatrix.softwareVirtualizationBaseline()
        val strategyUml = io.github.nyzeep.orchestella.ui.screens.wizard.ExecutionStrategyUi(
            offerMode = io.github.nyzeep.orchestella.runtime.capability.ExecutionStrategyAdmissionEvaluator.OfferMode.OPT_IN,
            defaultStrategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            selectedStrategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            selectableStrategies = listOf(
                FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
                FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            ),
            activeCapabilityMatrix = baseline,
            umlCapabilityMatrix = FullLinuxContract.CapabilityMatrix.userModeKernelBaseline(),
            preflightCode = io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.PreflightCode.READY,
            fallbackReason = io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.FallbackReason.NONE,
            notice = "",
            unsupportedUmlCapabilities = emptyList(),
            shouldShowCard = true,
            resolvedUmlKernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        val umlManifest = io.github.nyzeep.orchestella.ui.screens.wizard.WizardController
            .resolveEffectiveManifest("ubuntu", strategyUml)
        val expectedUml = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntuUmlFull()
        assertEquals(expectedUml.id(), umlManifest?.id())
        assertEquals(expectedUml.version(), umlManifest?.version())
        assertEquals(expectedUml.rootfsFileName(), umlManifest?.rootfsFileName())
        assertEquals(expectedUml.sha256(), umlManifest?.sha256())
        assertEquals(expectedUml.sizeBytes(), umlManifest?.sizeBytes())
        assertEquals(expectedUml.source(), umlManifest?.source())

        val strategyQemu = strategyUml.copy(
            selectedStrategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
        )
        val qemuManifest = io.github.nyzeep.orchestella.ui.screens.wizard.WizardController
            .resolveEffectiveManifest("ubuntu", strategyQemu)
        val expectedQemu = io.github.nyzeep.orchestella.runtime.distro.OfficialUbuntuCatalog.ubuntu()
        assertEquals(expectedQemu.id(), qemuManifest?.id())
        assertEquals(expectedQemu.version(), qemuManifest?.version())
        assertEquals(expectedQemu.rootfsFileName(), qemuManifest?.rootfsFileName())
        assertEquals(expectedQemu.sha256(), qemuManifest?.sha256())
        assertEquals(expectedQemu.sizeBytes(), qemuManifest?.sizeBytes())
        assertEquals(expectedQemu.source(), qemuManifest?.source())
    }

    @Test
    fun fullSmpProfileProjectsDebian13AsCreatableWhileKeepingFastProfileRefused() {
        val filesDir = tempFolder.newFolder("full-profile").toPath()
        val fastDebian = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "debian",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
        )
        assertFalse(fastDebian.creatable)

        val fullEntries = DistroCreatabilityProjection.project(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        val fullDebian = fullEntries.first { it.distroId == "debian" }
        val manifest = DistroCatalogRegistry.getInstance().require("debian")
        assertTrue(fullDebian.creatable)
        assertEquals("13", fullDebian.version)
        assertEquals(manifest.rootfsFileName(), fullDebian.rootfsFileName)
        assertEquals(manifest.sha256(), fullDebian.expectedSha256)
        assertEquals(manifest.sizeBytes(), fullDebian.expectedSizeBytes)
        assertTrue(fullDebian.missingRequirements.isEmpty())
        assertEquals(DistroCreatabilityProjection.VerificationState.NOT_STAGED, fullDebian.verificationState)

        val inputsDir = Files.createDirectories(filesDir.resolve("distro-inputs"))
        Files.write(inputsDir.resolve(manifest.rootfsFileName()), byteArrayOf(1, 2, 3))
        val badDebian = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "debian",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH, badDebian.verificationState)
    }

    @Test
    fun stagedSeedProbeSurfacesCorruptionInUmlRootfsAndExplainsNonQaRefusal() {
        val filesDir = tempFolder.newFolder("probe-consistency").toPath()
        val verdict = UmlDistroCapabilityCatalog.requireCreatable(
            "debian",
            UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        val umlRootfsDir = Files.createDirectories(filesDir.resolve("uml-rootfs"))
        Files.write(umlRootfsDir.resolve(verdict.expectedFileName()), byteArrayOf(9, 8, 7))

        val probe = UmlKernelAssets.probeStagedDistroSeed(filesDir, verdict)
        assertEquals(UmlKernelAssets.StagedSeedStatus.SIZE_MISMATCH, probe.status())

        val debianStatus = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "debian",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            hostPageSizeBytes = 4096,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(DistroCreatabilityProjection.VerificationState.SIZE_MISMATCH, debianStatus.verificationState)

        val nonQa16kAlpine = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "alpine",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
            hostPageSizeBytes = 16384,
            publicUmlProfileAllowed = true,
        )
        assertFalse(nonQa16kAlpine.creatable)
        assertTrue(nonQa16kAlpine.refusalReason?.contains("16 KB") == true)

        val unbundledAlpine = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "alpine",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = false,
        )
        assertFalse(unbundledAlpine.creatable)
        assertTrue(unbundledAlpine.refusalReason?.contains("未内置") == true)
    }

    @Test
    fun ubuntu2604FullProfileHasIndependentPublicAndQaCachesFrom2404() {
        val filesDir = tempFolder.newFolder("ubuntu-2604-proj").toPath()
        val qa26 = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            distroVersion = "26.04.1",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
        )
        assertTrue(qa26.creatable)
        assertEquals(UmlDistroCapabilityCatalog.DistroProfileStatus.CREATABLE, qa26.status)
        assertEquals("26.04.1", qa26.version)
        assertEquals("resolute", qa26.codename)
        assertFalse(qa26.requiresLocalQaImport)
        assertEquals("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz", qa26.rootfsFileName)
        assertEquals(
            "ba571e764a704e8b51ae92fddb5e1d9646884f07a563abda78b90ec5f3e3d335",
            qa26.expectedSha256,
        )
        assertEquals(241_502_076L, qa26.expectedSizeBytes)
        assertEquals(DistroCreatabilityProjection.VerificationState.NOT_STAGED, qa26.verificationState)

        // Alias selector resolves to the same pinned entry.
        val qa26Alias = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu-26.04",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
        )
        assertEquals(qa26, qa26Alias)

        // 4 KiB hosts with a bundled full profile can opt in outside QA.
        val public26 = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            distroVersion = "26.04.1",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
            publicUmlProfileAllowed = true,
        )
        assertEquals(qa26, public26)

        val host16k26 = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            distroVersion = "26.04.1",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 16384,
        )
        assertFalse(host16k26.creatable)
        assertEquals(DistroCreatabilityProjection.VerificationState.DISABLED, host16k26.verificationState)
        assertTrue(host16k26.refusalReason?.contains("16 KB") == true)

        // QEMU strategy keeps ubuntu pinned to 24.04 and rejects ubuntu 26.04.1 QA entry.
        val qemu26 = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            distroId = "ubuntu",
            distroVersion = "26.04.1",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
        )
        assertFalse(qemu26.creatable)

        val qemuLegacy = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.SOFTWARE_VIRTUALIZATION,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = false,
            umlRootfsDownloadEnabled = true,
        )
        assertTrue(qemuLegacy.creatable)
        assertEquals("24.04", qemuLegacy.version)

        // Cache coexistence: corrupt 26.04.1 seed does not alter legacy 24.04 status, and .part is ignored.
        val umlRootfsDir = Files.createDirectories(filesDir.resolve("uml-rootfs"))
        Files.write(umlRootfsDir.resolve("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz.part"), byteArrayOf(1, 2))
        val verdict26 = UmlDistroCapabilityCatalog.evaluate(
            "ubuntu", "26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
        )
        assertEquals(
            UmlKernelAssets.StagedSeedStatus.NOT_STAGED,
            UmlKernelAssets.probeStagedDistroSeed(filesDir, verdict26).status(),
        )
        val corrupt26 = umlRootfsDir.resolve("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz")
        Files.write(corrupt26, byteArrayOf(1, 2, 3))
        assertEquals(
            UmlKernelAssets.StagedSeedStatus.SIZE_MISMATCH,
            UmlKernelAssets.verifyLocalQaSeed(corrupt26, verdict26).status(),
        )
        val legacy24 = DistroCreatabilityProjection.evaluateForStrategy(
            strategy = FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
            distroId = "ubuntu",
            filesDir = filesDir,
            isolatedQaEnabled = true,
            umlRootfsDownloadEnabled = true,
            kernelProfile = UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
            hostPageSizeBytes = 4096,
        )
        assertTrue(legacy24.creatable)
        assertEquals("24.04", legacy24.version)
        assertEquals(DistroCreatabilityProjection.VerificationState.NOT_STAGED, legacy24.verificationState)
    }

    @Test
    fun distroMirrorProvisionerSeparatesResoluteDeb822FromNobleAndRejectsUnknownVersions() {
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename(null))
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename(""))
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename("latest"))
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename("24.04"))
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename("24.04.5"))
        assertEquals("noble", DistroMirrorProvisioner.resolveUbuntuCodename("noble"))
        assertEquals("jammy", DistroMirrorProvisioner.resolveUbuntuCodename("22.04"))
        assertEquals("resolute", DistroMirrorProvisioner.resolveUbuntuCodename("26.04"))
        assertEquals("resolute", DistroMirrorProvisioner.resolveUbuntuCodename("26.04.1"))
        assertEquals("resolute", DistroMirrorProvisioner.resolveUbuntuCodename("resolute"))

        for (bad in listOf("25.04", "26.10", "99.04", "unknown", "focal", "26.04 noble")) {
            val thrown = runCatching { DistroMirrorProvisioner.resolveUbuntuCodename(bad) }.exceptionOrNull()
            assertTrue("expected IllegalArgumentException for '$bad'", thrown is IllegalArgumentException)
            val genThrown = runCatching {
                DistroMirrorProvisioner.generateMirrorConfig(
                    "ubuntu", bad, DistroMirrorProvisioner.MirrorSource.OFFICIAL,
                )
            }.exceptionOrNull()
            assertTrue("expected generateMirrorConfig failure for '$bad'", genThrown is IllegalArgumentException)
        }

        assertEquals(
            "/etc/apt/sources.list.d/ubuntu.sources",
            DistroMirrorProvisioner.getTargetConfigPath("ubuntu", "26.04.1"),
        )
        assertEquals(
            "ubuntu.sources",
            DistroMirrorProvisioner.getConfigFileName("ubuntu", "26.04.1"),
        )
        assertEquals(
            "/etc/apt/sources.list",
            DistroMirrorProvisioner.getTargetConfigPath("ubuntu", "24.04"),
        )
        assertEquals(
            "/etc/apt/sources.list",
            DistroMirrorProvisioner.getTargetConfigPath("ubuntu"),
        )

        val resoluteCfg = DistroMirrorProvisioner.generateMirrorConfig(
            "ubuntu", "26.04.1", DistroMirrorProvisioner.MirrorSource.MULTI_TIER,
        )
        assertTrue(resoluteCfg.contains("URIs: https://archive.ubuntu.com/ubuntu/"))
        assertTrue(resoluteCfg.contains("URIs: https://security.ubuntu.com/ubuntu/"))
        assertTrue(resoluteCfg.contains("Suites: resolute resolute-updates resolute-backports"))
        assertTrue(resoluteCfg.contains("Suites: resolute-security"))
        assertTrue(resoluteCfg.contains("Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg"))
        assertFalse(resoluteCfg.contains("noble"))
        assertFalse(resoluteCfg.contains("ports.ubuntu.com"))
        assertFalse(resoluteCfg.contains("trusted=yes"))

        val nobleCfg = DistroMirrorProvisioner.generateMirrorConfig(
            "ubuntu", "24.04", DistroMirrorProvisioner.MirrorSource.OFFICIAL,
        )
        assertTrue(nobleCfg.contains("ports.ubuntu.com/ubuntu-ports/ noble"))
        assertFalse(nobleCfg.contains("resolute"))

        assertEquals(
            listOf("https://archive.ubuntu.com/ubuntu/", "https://security.ubuntu.com/ubuntu/"),
            DistroMirrorProvisioner.resolveMirrorUrls(
                "ubuntu", "26.04.1", DistroMirrorProvisioner.MirrorSource.MULTI_TIER,
            ),
        )
    }
}
