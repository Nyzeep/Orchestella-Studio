package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy;
import io.github.nyzeep.orchestella.runtime.contract.StorageContract.RootVolumeFormat;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.distro.DistroManifest;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle;
import io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig;
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardQualifiedQaFixture;
import io.github.nyzeep.orchestella.ui.screens.wizard.WizardUiState;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.Clock;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class DistroInstanceCreatorTest {
    @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void rejectsAlteredDebianArchiveBeforeInstanceOrRootVolumeExists() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        DistroInstanceCreator creator =
                new DistroInstanceCreator(
                        debianManifest(),
                        new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                        privateDirectory);

        try {
            creator.create(new ByteArrayInputStream("wrong-rootfs".getBytes(StandardCharsets.US_ASCII)), 12);
            fail("tampered archive must not create an Instance");
        } catch (DistroManifest.InputRejectedException expected) {
            assertEquals("rootfs-checksum-mismatch", expected.reason());
        }

        assertTrue(store.list().isEmpty());
        assertFalse(Files.exists(privateDirectory.resolve("root-volumes")));
    }

    @Test
    public void rejectsWrongDeclaredSizeWithoutReadingOrStagingAnInput() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        DistroInstanceCreator creator =
                new DistroInstanceCreator(
                        debianManifest(),
                        new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                        privateDirectory);
        InputStream unreadable =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw new IOException("stream was consumed");
                    }
                };

        try {
            creator.create(unreadable, 11);
            fail("incorrect declared size must be rejected before staging");
        } catch (DistroManifest.InputRejectedException expected) {
            assertEquals("rootfs-size-mismatch", expected.reason());
        }

        assertFalse(Files.exists(privateDirectory.resolve("distro-inputs")));
        assertTrue(store.list().isEmpty());
    }

    @Test
    public void stagedInputIsVerifiedWithoutReplacingTheDownload() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("staged-private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        DistroInstanceCreator creator = new DistroInstanceCreator(
                debianManifest(), new InstanceLifecycle.Controller(store, Clock.systemUTC()), privateDirectory);
        Path inputs = Files.createDirectory(privateDirectory.resolve("distro-inputs"));
        Path archive = inputs.resolve("rootfs.tar.xz");
        Files.write(archive, "wrong-debian".getBytes(StandardCharsets.UTF_8));

        try {
            creator.createFromStagedArchive(VmHardwareConfig.defaultConfig(),
                    InstanceUserConfig.defaultRoot(), null, null, null);
            fail("a same-size invalid staged archive must be rejected");
        } catch (DistroManifest.InputRejectedException expected) {
            assertEquals("rootfs-checksum-mismatch", expected.reason());
        }
        assertFalse(Files.exists(privateDirectory.resolve("root-volumes")));
        assertTrue(store.list().isEmpty());

        Files.write(archive, "valid-debian".getBytes(StandardCharsets.UTF_8));
        FileTime downloadTime = FileTime.from(Instant.parse("2026-10-01T00:00:00Z"));
        Files.setLastModifiedTime(archive, downloadTime);
        InstanceLifecycle.Instance created = creator.createFromStagedArchive(
                VmHardwareConfig.defaultConfig(), InstanceUserConfig.defaultRoot(), null, null, null);

        assertEquals(downloadTime, Files.getLastModifiedTime(archive));
        assertEquals("valid-debian", new String(Files.readAllBytes(archive), StandardCharsets.UTF_8));
        assertEquals(created.id(), store.load(created.id()).id());
    }

    @Test
    public void verifiedDebianArchiveCreatesPersistentStoppedInstanceAfterProvisioning() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        DistroInstanceCreator creator = new DistroInstanceCreator(debianManifest(), controller, privateDirectory);

        InstanceLifecycle.Instance created =
                creator.create(new ByteArrayInputStream("valid-debian".getBytes(StandardCharsets.US_ASCII)), 12);

        assertEquals(InstanceLifecycle.State.CREATED, created.state());
        assertEquals("debian", created.distro().id());
        assertEquals("13", created.distro().version());
        assertTrue(Files.isRegularFile(created.rootVolume()));
        assertEquals(DistroInstanceCreator.DEFAULT_ROOT_VOLUME_BYTES, Files.size(created.rootVolume()));
        assertEquals(
                "valid-debian",
                new String(Files.readAllBytes(privateDirectory.resolve("distro-inputs/rootfs.tar.xz")), StandardCharsets.US_ASCII));
        assertEquals(created.id(), store.load(created.id()).id());
        controller.beginProvisioning(created.id());
        assertEquals(InstanceLifecycle.State.PROVISIONING, store.load(created.id()).state());
        controller.completeProvisioning(created.id());
        assertEquals(InstanceLifecycle.State.STOPPED, store.load(created.id()).state());
    }

    @Test
    public void supportsBothAlpineAndDebianInstancesSideBySideInStore() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());

        DistroInstanceCreator alpineCreator = new DistroInstanceCreator(alpineManifest(), controller, privateDirectory);
        DistroInstanceCreator debianCreator = new DistroInstanceCreator(debianManifest(), controller, privateDirectory);

        InstanceLifecycle.Instance alpineInstance =
                alpineCreator.create(new ByteArrayInputStream("valid-alpine".getBytes(StandardCharsets.US_ASCII)), 12);
        InstanceLifecycle.Instance debianInstance =
                debianCreator.create(new ByteArrayInputStream("valid-debian".getBytes(StandardCharsets.US_ASCII)), 12);

        List<InstanceLifecycle.Instance> all = store.list();
        assertEquals(2, all.size());

        InstanceLifecycle.Instance loadedAlpine = store.load(alpineInstance.id());
        InstanceLifecycle.Instance loadedDebian = store.load(debianInstance.id());

        assertEquals("alpine", loadedAlpine.distro().id());
        assertEquals("3.24.1", loadedAlpine.distro().version());
        assertEquals("debian", loadedDebian.distro().id());
        assertEquals("13", loadedDebian.distro().version());
    }

    @Test
    public void verifiedArchiveWithCustomHardwareConfigAppliesConfig() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());

        DistroInstanceCreator creator = new DistroInstanceCreator(alpineManifest(), controller, privateDirectory);
        io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig customConfig =
                io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig.builder()
                        .cpuCores(4)
                        .ramMegabytes(4096)
                        .diskCapacityBytes(16L * 1024L * 1024L * 1024L)
                        .gpuAccelerationEnabled(true)
                        .build();

        InstanceLifecycle.Instance instance =
                creator.create(new ByteArrayInputStream("valid-alpine".getBytes(StandardCharsets.US_ASCII)), 12, customConfig);

        assertEquals(4, instance.hardwareConfig().cpuCores());
        assertEquals(4096, instance.hardwareConfig().ramMegabytes());
        assertEquals(16L * 1024L * 1024L * 1024L, instance.hardwareConfig().diskCapacityBytes());
        assertTrue(instance.hardwareConfig().gpuAccelerationEnabled());

        InstanceLifecycle.Instance loaded = store.load(instance.id());
        assertEquals(4, loaded.hardwareConfig().cpuCores());
        assertEquals(4096, loaded.hardwareConfig().ramMegabytes());
    }

    @Test
    public void creatorAcceptsAllManifestsFromRegistry() throws Exception {
        io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry registry =
                io.github.nyzeep.orchestella.runtime.distro.DistroCatalogRegistry.getInstance();
        Path privateDirectory = temporaryFolder.newFolder("registry-instances").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());

        for (String distroId : registry.supportedDistroIds()) {
            DistroManifest manifest = registry.get(distroId);
            DistroInstanceCreator creator = new DistroInstanceCreator(manifest, controller, privateDirectory);
            assertEquals(distroId, creator.manifest().id());
            assertEquals(manifest.rootfsFileName(), creator.manifest().rootfsFileName());
        }
    }

    @Test
    public void createsInstanceWithCustomUserCredentialsAndHostname() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("private-user-creds").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        DistroInstanceCreator creator =
                new DistroInstanceCreator(
                        alpineManifest(),
                        new InstanceLifecycle.Controller(store, Clock.systemUTC()),
                        privateDirectory);

        io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig =
                new io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig("developer", "DevPass2026", true, "workstation");

        InstanceLifecycle.Instance instance =
                creator.create(
                        new ByteArrayInputStream("valid-alpine".getBytes(StandardCharsets.US_ASCII)),
                        12,
                        VmHardwareConfig.defaultConfig(),
                        userConfig);

        assertEquals("developer", instance.defaultUser());
        assertEquals("DevPass2026", instance.guestPassword());
        assertEquals("workstation", instance.hostname());

        InstanceLifecycle.Instance loaded = store.load(instance.id());
        assertEquals("developer", loaded.defaultUser());
        assertEquals("DevPass2026", loaded.guestPassword());
        assertEquals("workstation", loaded.hostname());
    }

    @Test
    public void createsDebianInstanceWithPersistedFullProfileKernelId() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("deb-kernel-profile").toPath();
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(privateDirectory.resolve("instances"));
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        DistroInstanceCreator creator = new DistroInstanceCreator(debianManifest(), controller, privateDirectory);

        io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig userConfig =
                new io.github.nyzeep.orchestella.runtime.instance.InstanceUserConfig("orchdev", "Pass1234", true, "qa-uml-debian");
        io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.InstanceExecutionIdentity identity =
                io.github.nyzeep.orchestella.runtime.contract.ExecutionPolicyContract.InstanceExecutionIdentity.explicit(
                        io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                        io.github.nyzeep.orchestella.runtime.contract.StorageContract.RootVolumeFormat.RAW_SPARSE);

        InstanceLifecycle.Instance created = creator.create(
                new ByteArrayInputStream("valid-debian".getBytes(StandardCharsets.US_ASCII)),
                12,
                VmHardwareConfig.defaultConfig(),
                userConfig,
                null,
                identity,
                "full-smp-arm64");

        InstanceLifecycle.Instance loaded = store.load(created.id());
        assertEquals("full-smp-arm64", loaded.kernelProfile());
        assertEquals(
                io.github.nyzeep.orchestella.runtime.contract.FullLinuxContract.ExecutionStrategy.USER_MODE_KERNEL,
                loaded.executionIdentity().strategy().strategy());
        assertEquals("orchdev", loaded.defaultUser());
    }

    @Test
    public void wizardSoftwareOverrideSurvivesCreationAndReload() throws Exception {
        Path privateDirectory = temporaryFolder.newFolder("debian-compatibility").toPath();
        Path storeDirectory = privateDirectory.resolve("instances");
        InstanceLifecycle.FileStore store = new InstanceLifecycle.FileStore(storeDirectory);
        InstanceLifecycle.Controller controller = new InstanceLifecycle.Controller(store, Clock.systemUTC());
        DistroInstanceCreator creator = new DistroInstanceCreator(
                debianManifest(), controller, privateDirectory, 16L * 1024L * 1024L);

        WizardQualifiedQaFixture fixture = WizardQualifiedQaFixture.INSTANCE;
        InstanceCreationWizardModel model = fixture.model(InstanceCreationWizardModel.CreationStep.STEP_STARTUP_TASKS);
        assertEquals(ExecutionStrategy.USER_MODE_KERNEL,
                WizardUiState.Companion.of(model, fixture.getFacts()).getHardware()
                        .getExecutionStrategy().getSelectedStrategy());
        model.selectExecutionStrategy(ExecutionStrategy.SOFTWARE_VIRTUALIZATION);
        var strategy = WizardUiState.Companion.of(model, fixture.getFacts()).getHardware().getExecutionStrategy();

        byte[] archive = "valid-debian".getBytes(StandardCharsets.US_ASCII);
        InstanceLifecycle.Instance created = creator.create(
                new ByteArrayInputStream(archive), archive.length, model.getHardwareConfig(),
                model.getUserConfig(), fixture.getFacts().getDeviceFloor(), strategy.getCreationExecutionIdentity(), null);

        InstanceLifecycle.Instance loaded = new InstanceLifecycle.FileStore(storeDirectory).load(created.id());
        assertEquals(ExecutionStrategy.SOFTWARE_VIRTUALIZATION, loaded.executionIdentity().strategy().strategy());
        assertEquals(RootVolumeFormat.RAW_SPARSE, loaded.executionIdentity().volumeFormat().format());
        assertNull(loaded.kernelProfile());
        assertEquals("QEMU 软件模拟", ExecutionStrategyPresentation.forInstance(loaded, null).getLabel());
    }

    @Test
    public void almalinuxUmlProvisionFailsClosedUntilCandidateValidationIsAuthorized() throws Exception {
        Path root = temporaryFolder.newFolder("alma-uml-admission").toPath();
        Path seed = root.resolve("AlmaLinux-9.9-Container-Base-20261116.aarch64-uml-rootfs.tar.gz");
        io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner provisioner =
                new io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner(
                        (spec, columns, rows) -> {
                            throw new AssertionError("UML must not spawn for a refused seed");
                        },
                        new io.github.nyzeep.orchestella.runtime.engineuml.UmlRootReservationRegistry(),
                        staging -> {},
                        path -> Long.MAX_VALUE,
                        Clock.systemUTC());
        long capacity = 12L * 1024L * 1024L * 1024L;

        // 未授权：在任何目标盘创建/装配之前以 uml-provision-distro-refused 关闭。
        try {
            provisioner.provision(almalinuxProvisionRequest(
                    root, seed, capacity, false));
            fail("unauthorized AlmaLinux UML provisioning must fail closed");
        } catch (io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                .ProvisionException refused) {
            assertEquals(
                    io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                            .REASON_DISTRO_REFUSED,
                    refused.reason());
            assertTrue(refused.getMessage().contains("uml-provision-distro-refused"));
        }
        assertFalse(Files.exists(root.resolve("alma-root.raw")));

        // 授权（w0208 候选验收）：通过发行版门，进入种子装配；缺种子时停在输入校验，
        // 不会真的启动 UML。断言 reason 已不再是发行版拒绝。
        try {
            provisioner.provision(almalinuxProvisionRequest(
                    root, seed, capacity, true));
            fail("a missing seed tarball must stop before any UML boot");
        } catch (io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                .ProvisionException entered) {
            assertEquals(
                    io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                            .REASON_PARTIAL_INPUT,
                    entered.reason());
            assertFalse(
                    io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                            .REASON_DISTRO_REFUSED.equals(entered.reason()));
        }
        assertFalse(Files.exists(root.resolve("alma-root.raw")));
    }

    private static io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
            .ProvisionRequest almalinuxProvisionRequest(
            Path root, Path seed, long capacityBytes, boolean candidateValidationAllowed) {
        return new io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                .ProvisionRequest(
                "alma-uml-test",
                "generation-1",
                root.resolve("alma-root.raw"),
                capacityBytes,
                "alma-host",
                new io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                        .SeedInput(
                        "almalinux",
                        "9.9",
                        seed,
                        null,
                        null,
                        "0000000000000000000000000000000000000000000000000000000000000000",
                        68_561_576L),
                io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner
                        .ProvisionMode.CREATE_NEW,
                null,
                root.resolve("libuml_kernel.so").toString(),
                root.resolve("libuml_stub.so").toString(),
                root.resolve("runtime"),
                new Object(),
                (instanceId, generation) -> true,
                null,
                900_000L,
                200L,
                200L,
                200L,
                io.github.nyzeep.orchestella.runtime.engineuml.UmlDistroCapabilityCatalog
                        .KernelProfile.FULL_SMP_ARM64,
                null,
                candidateValidationAllowed);
    }

    private static DistroManifest debianManifest() {
        return new DistroManifest(
                "debian",
                "13",
                "aarch64",
                "https://example.invalid/rootfs.tar.xz",
                "rootfs.tar.xz",
                "3bf1e764eb3dc04530ca105b0d8f6c99606367b96a65124154ce7e43d6ba22d4",
                12);
    }

    private static DistroManifest alpineManifest() {
        return new DistroManifest(
                "alpine",
                "3.24.1",
                "aarch64",
                "https://example.invalid/alpine-minirootfs-3.24.1-aarch64.tar.gz",
                "alpine-minirootfs-3.24.1-aarch64.tar.gz",
                "2872e213efe4004c51574102e876b5a7f0c71017457a33ab0dcfcba27cbdc64c",
                12);
    }
}
