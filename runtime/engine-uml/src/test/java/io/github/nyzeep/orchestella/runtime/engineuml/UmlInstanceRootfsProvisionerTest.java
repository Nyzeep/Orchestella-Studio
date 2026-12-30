package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class UmlInstanceRootfsProvisionerTest {
    @Test
    public void voidStagesSupervisedRunitServicesAndNativeAccountWithoutSystemdOrApt() {
        assertTrue(UmlDistroCapabilityCatalog.VersionedInstall.VOID_MUSL.usesUserConsole(true));
        assertFalse(UmlDistroCapabilityCatalog.VersionedInstall.FEDORA_45.usesUserConsole(true));
        assertFalse(UmlDistroCapabilityCatalog.VersionedInstall.RESOLUTE.usesUserConsole(true));
        var profile = UmlDistroCapabilityCatalog.resolveRuntimeProfile("void", "20250202-musl",
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        var guest = new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                null, "orchdev", "temporary-value", true, null, null);
        String script = UmlInstanceRootfsProvisioner.buildProvisionGuestScript(
                "test-void", profile, profile.verdict().expectedSha256(), "test-volume",
                tempFolder.getRoot().toPath(), profile.verdict().expectedFileName(), guest);
        for (String expected : List.of("xzcat", "check_decomp", "musl_loader", "verify_xbps",
                "/etc/runit/runsvdir/default", "setup-creds.sh", "guest-agent-launcher.sh",
                "setsid -c", "uml-network.sh", "runit-stopped", "usermod -p '!' root",
                "useradd -m -s /bin/bash 'orchdev'", "chpasswd", "visudo", "verify_init",
                "00-00-orchestella-user.sh", "fail_prov login_tools", "fail_prov exchange_verify")) {
            assertTrue(expected, script.contains(expected));
        }
        assertFalse(script.contains("temporary-value"));
        assertFalse(script.contains("systemd"));
        assertFalse(script.contains("/etc/apt/"));
        assertFalse(script.contains("cp /guest-assets/um-command.sh"));
    }

    private static final String ALPINE_PIN =
            "6bf491907b705caa5fc65773fbbc1d0954530b6c455d4446f670a4c1fdcea489";
    private static final long ALPINE_SIZE = 3_981_043L;
    private static final Clock FIXED_CLOCK =
            Clock.fixed(Instant.ofEpochMilli(1_790_000_000_000L), ZoneOffset.UTC);

    @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void provisionsExt4RootVolumeAtomicallyAndSweepsTempPartFile() throws Exception {
        Path workDir = tempFolder.newFolder("happy").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-1.raw");
        Path seedTar = Files.createFile(workDir.resolve("alpine.tar.gz"));
        byte[] tarBytes = "SYNTHETIC_ALPINE_TAR_PAYLOAD".getBytes(StandardCharsets.UTF_8);
        Files.write(seedTar, tarBytes);
        String sha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicReference<UmlLaunchSpec> seenSpec = new AtomicReference<>();
        AtomicBoolean callbackRan = new AtomicBoolean(false);
        Object writeLock = new Object();

        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            seenSpec.set(spec);
            Path stageDir = spec.ephemeralRootDir();
            assertTrue(Files.isRegularFile(stageDir.resolve("sbin/mkfs.ext4")));
            assertTrue(Files.isRegularFile(stageDir.resolve("etc/mke2fs.conf")));
            assertTrue(Files.isRegularFile(stageDir.resolve("bin/busybox")));
            assertTrue(Files.isRegularFile(stageDir.resolve("um-command.sh")));
            assertTrue(Files.isRegularFile(stageDir.resolve("guest-assets/um-command.sh")));
            assertTrue(Files.isRegularFile(stageDir.resolve("guest-assets/etc/orchestella/bridge-agent.sh")));

            Path tempPart = spec.ubd0Path();
            assertTrue(tempPart.getFileName().toString().contains(".provision-"));
            assertTrue(tempPart.getFileName().toString().endsWith(".part"));
            assertEquals(volumesDir.toAbsolutePath().normalize(), tempPart.getParent().toAbsolutePath().normalize());
            assertTrue(!Files.exists(targetVolume));

            writeValidExt4Magic(tempPart, StorageContract.MIN_ROOT_VOLUME_BYTES);
            String okLine = extractSuccessTokenFromScript(
                    Files.readString(stageDir.resolve("um-command.sh")));
            return new FakeProvisionProcess(0, okLine + "\n", false, true);
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        UmlInstanceRootfsProvisioner.ProvisionRequest request =
                new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-1",
                        "gen-1",
                        targetVolume,
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "qa-uml-alpine",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "alpine",
                                "3.22.2",
                                seedTar,
                                null,
                                null,
                                sha,
                                tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel.so",
                        "/system/lib/libuml_stub.so",
                        runtimeDir,
                        writeLock,
                        (instId, gen) -> true,
                        receipt -> {
                            assertTrue(Thread.holdsLock(writeLock));
                            callbackRan.set(true);
                        },
                        5_000L,
                        500L,
                        500L,
                        500L);

        UmlInstanceRootfsProvisioner.ProvisionReceipt receipt = provisioner.provision(request);
        assertEquals(targetVolume.toAbsolutePath().normalize(), receipt.rootVolume());
        assertEquals("alpine", receipt.distroId());
        assertEquals(sha, receipt.rootfsSha256());
        assertFalse(receipt.replacedExisting());
        assertTrue(callbackRan.get());
        assertFalse(registry.isReserved(targetVolume));
        assertEquals(
                UmlVolumeInspector.VolumeState.EXT4_READY,
                UmlVolumeInspector.inspect(targetVolume).state());

        // Only targetVolume remains in volumesDir (no lingering .part files); stage dir swept.
        try (var list = Files.list(volumesDir)) {
            assertEquals(List.of(targetVolume.getFileName().toString()),
                    list.map(p -> p.getFileName().toString()).toList());
        }
        assertFalse(Files.exists(seenSpec.get().ephemeralRootDir()));
    }

    @Test
    public void rejectsPartialDownloadChecksumMismatchInvalidPathsAndUnverifiedSeedWithoutTouchingTarget()
            throws Exception {
        Path workDir = tempFolder.newFolder("rejections").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-2.raw");
        byte[] oldBytes = "EXISTING_DO_NOT_TOUCH".getBytes(StandardCharsets.UTF_8);
        Files.write(targetVolume, oldBytes);

        byte[] tarBytes = "GOOD_TAR".getBytes(StandardCharsets.UTF_8);
        String goodSha = sha256(tarBytes);
        Path goodTar = workDir.resolve("alpine.tar.gz");
        Files.write(goodTar, tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicBoolean spawnCalled = new AtomicBoolean(false);
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    spawnCalled.set(true);
                    return new FakeProvisionProcess(0, "", false, true);
                },
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        // 1. Partial download (.part input name or wrong byte size)
        Path partTar = workDir.resolve("alpine.tar.gz.part");
        Files.write(partTar, tarBytes);
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_PARTIAL_INPUT,
                () -> provisioner.provision(baseRequest(
                        "inst-2", "g1", targetVolume, partTar, goodSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig")));

        Path truncatedTar = workDir.resolve("truncated.tar.gz");
        Files.write(truncatedTar, "GOOD".getBytes(StandardCharsets.UTF_8));
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_PARTIAL_INPUT,
                () -> provisioner.provision(baseRequest(
                        "inst-2", "g1", targetVolume, truncatedTar, goodSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig")));

        // 2. Checksum mismatch
        Path wrongTar = workDir.resolve("corrupt.tar.gz");
        Files.write(wrongTar, "BAD_TAR!".getBytes(StandardCharsets.UTF_8));
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_CHECKSUM_MISMATCH,
                () -> provisioner.provision(baseRequest(
                        "inst-2", "g1", targetVolume, wrongTar, goodSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig")));

        // 3. Invalid target path (.part suffix)
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_INVALID_PATH,
                () -> provisioner.provision(baseRequest(
                        "inst-2", "g1", volumesDir.resolve("bad.part"), goodTar, goodSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null)));

        // 4. Unverified hostfs seed sidecar
        Path seedDir = Files.createDirectories(workDir.resolve("seed-tree"));
        Path sidecar = workDir.resolve("seed-tree.verified");
        Files.writeString(sidecar, "pin=" + "0".repeat(64) + "\n");
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_SEED_UNVERIFIED,
                () -> provisioner.provision(baseRequest(
                        "inst-2", "g1", targetVolume, goodTar, goodSha, tarBytes.length,
                        seedDir, sidecar, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "mig")));

        // 5. Refused distros (Debian 13 & Arch)
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_DISTRO_REFUSED,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-2",
                        "g1",
                        volumesDir.resolve("deb.raw"),
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "deb",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "debian", "13", goodTar, null, null, goodSha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/k",
                        "/s",
                        runtimeDir,
                        new Object(),
                        (i, g) -> true,
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L)));

        assertFalse(spawnCalled.get());
        assertArrayEquals(oldBytes, Files.readAllBytes(targetVolume));
    }

    @Test
    public void enospcAndKilledGuestPreserveExistingDiskAndCleanUpTempFiles() throws Exception {
        Path workDir = tempFolder.newFolder("failures").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-3.raw");
        byte[] oldVolumeBytes = new byte[4096];
        oldVolumeBytes[0x438] = 0x53;
        oldVolumeBytes[0x439] = (byte) 0xEF;
        oldVolumeBytes[2048] = 42;
        Files.write(targetVolume, oldVolumeBytes);
        String oldSha = sha256(oldVolumeBytes);

        byte[] tarBytes = "SEED_TAR".getBytes(StandardCharsets.UTF_8);
        Path tar = workDir.resolve("alpine.tar.gz");
        Files.write(tar, tarBytes);
        String tarSha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();

        // ENOSPC via StorageSpaceChecker
        UmlInstanceRootfsProvisioner lowSpaceProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(0, "", false, true),
                registry,
                noopToolchainStager(),
                path -> 1024L,
                FIXED_CLOCK);
        assertThrows(
                StorageContract.InsufficientStorageException.class,
                () -> lowSpaceProvisioner.provision(baseRequest(
                        "inst-3", "g1", targetVolume, tar, tarSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "upgrade")));
        assertEquals(oldSha, sha256(Files.readAllBytes(targetVolume)));
        assertFalse(registry.isReserved(targetVolume));

        // Killed / failed guest during explicit migration
        UmlInstanceRootfsProvisioner killedProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    Files.write(spec.ubd0Path(), new byte[] {1, 2, 3, 4});
                    return new FakeProvisionProcess(137, "Killed\nORCHESTELLA_UML_PROVISION_FAIL step=mkfs rc=137\n", false, true);
                },
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_GUEST_FAILED,
                () -> killedProvisioner.provision(baseRequest(
                        "inst-3", "g2", targetVolume, tar, tarSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT, "upgrade")));
        assertEquals(oldSha, sha256(Files.readAllBytes(targetVolume)));
        assertFalse(registry.isReserved(targetVolume));
        try (var list = Files.list(volumesDir)) {
            assertEquals(List.of("inst-3.raw"), list.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    public void unconfirmedGuestStopRetainsReservationAndBlocksRelaunch() throws Exception {
        Path workDir = tempFolder.newFolder("unconfirmed").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-4.raw");
        byte[] tarBytes = "SEED_TAR".getBytes(StandardCharsets.UTF_8);
        Path tar = workDir.resolve("alpine.tar.gz");
        Files.write(tar, tarBytes);
        String tarSha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        UmlInstanceRootfsProvisioner hungProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(0, "booting...\n", true, false),
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED,
                () -> hungProvisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-4",
                        "g1",
                        targetVolume,
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "qa",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "alpine", "3.22.2", tar, null, null, tarSha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/k",
                        "/s",
                        runtimeDir,
                        new Object(),
                        (i, g) -> true,
                        null,
                        50L,
                        10L,
                        10L,
                        200L)));

        assertTrue(registry.isReserved(targetVolume));
        assertFalse(Files.exists(targetVolume));
        assertThrows(
                UmlRootReservationRegistry.RootVolumeBusyException.class,
                () -> hungProvisioner.provision(baseRequest(
                        "inst-4", "g2", targetVolume, tar, tarSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null)));
    }

    @Test
    public void lateGenerationAndDuplicateCreateFailClosedWithoutOverwritingPublishedDisk()
            throws Exception {
        Path workDir = tempFolder.newFolder("late-dup").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-5.raw");
        byte[] tarBytes = "SEED_TAR".getBytes(StandardCharsets.UTF_8);
        Path tar = workDir.resolve("alpine.tar.gz");
        Files.write(tar, tarBytes);
        String tarSha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicBoolean stillCurrent = new AtomicBoolean(true);
        UmlInstanceRootfsProvisioner lateProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    writeValidExt4Magic(spec.ubd0Path(), StorageContract.MIN_ROOT_VOLUME_BYTES);
                    stillCurrent.set(false);
                    String okLine = extractSuccessTokenFromScript(
                            Files.readString(spec.ephemeralRootDir().resolve("um-command.sh")));
                    return new FakeProvisionProcess(0, okLine + "\n", false, true);
                },
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_STALE_GENERATION,
                () -> lateProvisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-5",
                        "stale-gen",
                        targetVolume,
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "qa",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "alpine", "3.22.2", tar, null, null, tarSha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/k",
                        "/s",
                        runtimeDir,
                        new Object(),
                        (i, g) -> stillCurrent.get(),
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L)));
        assertFalse(Files.exists(targetVolume));

        // Duplicate create on existing EXT4_READY volume fails closed under CREATE_NEW.
        writeValidExt4Magic(targetVolume, 4096L);
        String existingSha = sha256(Files.readAllBytes(targetVolume));
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION,
                () -> lateProvisioner.provision(baseRequest(
                        "inst-5", "g2", targetVolume, tar, tarSha, tarBytes.length,
                        null, null, runtimeDir, UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null)));
        assertEquals(existingSha, sha256(Files.readAllBytes(targetVolume)));
    }

    @Test
    public void posixPermissionsAndSymlinksOnStagingArePreservedForLinuxHosts() throws Exception {
        Path probe = tempFolder.newFolder("posix-probe").toPath();
        assumeTrue(
                "POSIX permissions require Linux/CI host",
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));

        Path tar = probe.resolve("alpine.tar.gz");
        byte[] tarBytes = "POSIX_TAR".getBytes(StandardCharsets.UTF_8);
        Files.write(tar, tarBytes);
        String tarSha = sha256(tarBytes);

        // Symlinked target path must be rejected fail-closed.
        Path realFile = Files.createFile(probe.resolve("real.raw"));
        Path symlinkTarget = probe.resolve("link.raw");
        Files.createSymbolicLink(symlinkTarget, realFile);

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(0, "", false, true),
                new UmlRootReservationRegistry(),
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_INVALID_PATH,
                () -> provisioner.provision(baseRequest(
                        "inst-posix", "g1", symlinkTarget, tar, tarSha, tarBytes.length,
                        null, null, probe.resolve("rt"), UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null)));

        // Staging um-command.sh carries 0755 on POSIX host.
        AtomicReference<Set<PosixFilePermission>> stagedPerms = new AtomicReference<>();
        UmlInstanceRootfsProvisioner okProvisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    try {
                        stagedPerms.set(Files.getPosixFilePermissions(
                                spec.ephemeralRootDir().resolve("um-command.sh")));
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    writeValidExt4Magic(spec.ubd0Path(), StorageContract.MIN_ROOT_VOLUME_BYTES);
                    String okLine;
                    try {
                        okLine = extractSuccessTokenFromScript(
                                Files.readString(spec.ephemeralRootDir().resolve("um-command.sh")));
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    return new FakeProvisionProcess(0, okLine + "\n", false, true);
                },
                new UmlRootReservationRegistry(),
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        okProvisioner.provision(baseRequest(
                "inst-posix", "g2", probe.resolve("out.raw"), tar, tarSha, tarBytes.length,
                null, null, probe.resolve("rt"), UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW, null));
        assertNotNull(stagedPerms.get());
        assertTrue(stagedPerms.get().contains(PosixFilePermission.OWNER_EXECUTE));
        assertTrue(stagedPerms.get().contains(PosixFilePermission.OTHERS_EXECUTE));
    }

    @Test
    public void explicitMigrationRestoresOriginalExt4VolumeIfPublishedCallbackFails()
            throws Exception {
        Path workDir = tempFolder.newFolder("rollback").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-rollback.raw");
        writeValidExt4Magic(targetVolume, StorageContract.MIN_ROOT_VOLUME_BYTES);
        try (var ch = Files.newByteChannel(
                targetVolume, java.nio.file.StandardOpenOption.WRITE)) {
            ch.position(0x500);
            ch.write(java.nio.ByteBuffer.wrap("ORIGINAL_USER_MARKER".getBytes(StandardCharsets.UTF_8)));
        }
        String originalSha = sha256File(targetVolume);

        byte[] tarBytes = "REPLACEMENT_TAR_BYTES".getBytes(StandardCharsets.UTF_8);
        Path tar = workDir.resolve("alpine.tar.gz");
        Files.write(tar, tarBytes);
        String tarSha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    writeValidExt4Magic(spec.ubd0Path(), StorageContract.MIN_ROOT_VOLUME_BYTES);
                    String okLine;
                    try {
                        okLine = extractSuccessTokenFromScript(
                                Files.readString(spec.ephemeralRootDir().resolve("um-command.sh")));
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                    return new FakeProvisionProcess(0, okLine + "\n", false, true);
                },
                registry,
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        UmlInstanceRootfsProvisioner.ProvisionRequest failingPublishRequest =
                new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-rollback",
                        "gen-rb-1",
                        targetVolume,
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "qa-uml-alpine",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "alpine", "3.22.2", tar, null, null, tarSha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT,
                        "explicit-rollback-test",
                        "/k",
                        "/s",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        receipt -> {
                            throw new IOException("simulated metadata write failure");
                        },
                        5_000L,
                        500L,
                        500L,
                        500L);

        assertThrows(IOException.class, () -> provisioner.provision(failingPublishRequest));
        assertEquals(originalSha, sha256File(targetVolume));
        byte[] restoredMarker = new byte["ORIGINAL_USER_MARKER".length()];
        try (var ch = Files.newByteChannel(targetVolume, java.nio.file.StandardOpenOption.READ)) {
            ch.position(0x500);
            ch.read(java.nio.ByteBuffer.wrap(restoredMarker));
        }
        assertArrayEquals("ORIGINAL_USER_MARKER".getBytes(StandardCharsets.UTF_8), restoredMarker);
        assertFalse(registry.isReserved(targetVolume));
        try (var list = Files.list(volumesDir)) {
            assertEquals(List.of("inst-rollback.raw"),
                    list.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    public void persistentGuestNetworkScriptsShutdownCleanlyAndUseAlignedRelayTimeout() {
        String init = UmlPersistentGuestScripts.persistentUmCommandScript();
        String forward = UmlPersistentGuestScripts.forwardConnectionScript();

        assertTrue(init.contains("net_pid=$!"));
        assertTrue(init.contains("kill \"$agent_pid\" \"$net_pid\""));
        assertTrue(init.contains("umount /etc/resolv.conf"));
        assertTrue(init.indexOf("umount /etc/resolv.conf") < init.indexOf("mount -o remount,ro /"));

        assertTrue(forward.contains("nc -w 300 127.0.0.1 \"$port\""));
        assertFalse(forward.contains("nc -w 3 "));
        assertFalse(forward.contains("timeout -k 1 300"));
        assertTrue(forward.contains("-ne " + UmlNetworkProfile.GUEST_RELAY_PORT));
    }

    @Test
    public void provisionsDebian13TarXzOnFullSmpArm64WithSystemdUnitsAndPaxExtractor()
            throws Exception {
        Path workDir = tempFolder.newFolder("debian-full").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("deb-1.raw");
        Path seedTar = Files.createFile(workDir.resolve("debian-13-rootfs.tar.xz"));
        byte[] tarBytes = "SYNTHETIC_DEBIAN_TAR_XZ".getBytes(StandardCharsets.UTF_8);
        Files.write(seedTar, tarBytes);
        String sha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicReference<String> provisionScript = new AtomicReference<>();
        AtomicReference<String> markerContent = new AtomicReference<>();
        AtomicBoolean hadAgentService = new AtomicBoolean(false);
        AtomicBoolean hadCredsService = new AtomicBoolean(false);
        AtomicBoolean hadTerminalIntegration = new AtomicBoolean(false);
        AtomicBoolean hadShellBundle = new AtomicBoolean(false);
        AtomicBoolean hadEnvLoader = new AtomicBoolean(false);
        AtomicBoolean hadGraphicsLoader = new AtomicBoolean(false);
        AtomicBoolean hadGuestAgentBinary = new AtomicBoolean(false);

        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            Path stageDir = spec.ephemeralRootDir();
            assertTrue(Files.isRegularFile(stageDir.resolve("opt/droidlayer/guest-agent")));
            hadGuestAgentBinary.set(true);
            try {
                provisionScript.set(Files.readString(stageDir.resolve("um-command.sh")));
                Path ga = stageDir.resolve("guest-assets");
                markerContent.set(Files.readString(ga.resolve("etc/orchestella/provision-marker")));
                hadAgentService.set(Files.isRegularFile(
                        ga.resolve("etc/systemd/system/orchestella-guest-agent.service")));
                hadCredsService.set(Files.isRegularFile(
                        ga.resolve("etc/systemd/system/orchestella-uml-creds.service")));
                hadTerminalIntegration.set(Files.isRegularFile(
                        ga.resolve("etc/profile.d/20-orchestella-terminal-integration.sh")));
                hadEnvLoader.set(Files.isRegularFile(
                        ga.resolve("etc/profile.d/00-orchestella-env.sh")));
                hadGraphicsLoader.set(Files.isRegularFile(
                        ga.resolve("etc/profile.d/10-orchestella-graphics.sh")));
                hadShellBundle.set(Files.isRegularFile(
                        ga.resolve("etc/orchestella/shell/orchestella-prompt.sh"))
                        && Files.isRegularFile(
                                ga.resolve("etc/orchestella/shell/00-orchestella-env.sh"))
                        && Files.isRegularFile(
                                ga.resolve("etc/orchestella/shell/10-orchestella-graphics.sh"))
                        && Files.isRegularFile(
                                ga.resolve("etc/orchestella/shell/20-orchestella-terminal-integration.sh"))
                        && Files.isRegularFile(
                                ga.resolve("etc/orchestella/shell/aliases.sh")));
                assertFalse("Debian rootfs must not stage Alpine /um-command.sh",
                        Files.exists(ga.resolve("um-command.sh")));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            writeValidExt4Magic(spec.ubd0Path(), 4L * 1024L * 1024L * 1024L);
            String okLine = extractSuccessTokenFromScript(provisionScript.get());
            return new FakeProvisionProcess(0, okLine + "\n", false, true);
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                registry,
                debianToolchainStager(),
                path -> 8L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        UmlInstanceRootfsProvisioner.ProvisionRequest request =
                new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-deb-1",
                        "gen-deb-1",
                        targetVolume,
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-debian",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "debian",
                                "13",
                                seedTar,
                                null,
                                null,
                                sha,
                                tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);

        UmlInstanceRootfsProvisioner.ProvisionReceipt receipt = provisioner.provision(request);
        assertEquals("debian", receipt.distroId());
        assertEquals("13", receipt.distroVersion());
        assertTrue(hadGuestAgentBinary.get());
        assertTrue(hadAgentService.get());
        assertTrue(hadCredsService.get());
        assertTrue(hadTerminalIntegration.get());
        assertTrue(hadEnvLoader.get());
        assertTrue(hadGraphicsLoader.get());
        assertTrue(hadShellBundle.get());
        // The provisioning guest must actually copy the bundle into the new ext4 root.
        assertTrue(provisionScript.get().contains("/mnt/target/etc/profile.d/10-orchestella-graphics.sh"));
        assertTrue(provisionScript.get().contains("mkdir -p /mnt/target/etc/orchestella/shell"));
        assertTrue(provisionScript.get().contains("/mnt/target/etc/orchestella/shell/${shell_asset##*/}"));
        assertTrue(markerContent.get().contains("kernel_profile=full-smp-arm64"));
        assertTrue(markerContent.get().contains("init_path=/sbin/init"));
        assertTrue(provisionScript.get().contains("acl,user_xattr"));
        assertTrue(provisionScript.get().contains("xzcat"));
        assertTrue(provisionScript.get().contains("--numeric-owner"));
        assertTrue(provisionScript.get().contains("--acls"));
        assertTrue(provisionScript.get().contains("--xattrs"));
        assertTrue(provisionScript.get().contains("--xattrs-include='*'"));
        assertTrue(provisionScript.get().contains("orchestella-guest-agent"));
        assertTrue(provisionScript.get().contains("/sbin/init"));
    }

    @Test
    public void provisionsNativeSystemdWithFeatureBundleOrdinaryUserSudoAndSignedMirror()
            throws Exception {
        GuestFeatureBundleExtractor.Bundle bundle = GuestInitTestFixture.loadFeatureBundle();

        Path workDir = tempFolder.newFolder("debian-features-user").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("deb-feat.raw");
        Path seedTar = Files.createFile(workDir.resolve("debian-13-rootfs.tar.xz"));
        byte[] tarBytes = "SYNTHETIC_DEBIAN_TAR_XZ_FEATURES".getBytes(StandardCharsets.UTF_8);
        Files.write(seedTar, tarBytes);
        String sha = sha256(tarBytes);

        UmlRootReservationRegistry registry = new UmlRootReservationRegistry();
        AtomicReference<String> provisionScript = new AtomicReference<>();
        AtomicReference<String> provStateContent = new AtomicReference<>();
        AtomicReference<String> readyUnitContent = new AtomicReference<>();
        AtomicReference<String> instanceUserContent = new AtomicReference<>();
        AtomicReference<String> bundleVersionContent = new AtomicReference<>();
        AtomicReference<String> sourcesListContent = new AtomicReference<>();
        AtomicBoolean profilectlStaged = new AtomicBoolean(false);
        AtomicBoolean inputsJsonStaged = new AtomicBoolean(false);

        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            Path stageDir = spec.ephemeralRootDir();
            try {
                provisionScript.set(Files.readString(stageDir.resolve("um-command.sh")));
                Path ga = stageDir.resolve("guest-assets");
                assertTrue(Files.readString(ga.resolve("etc/orchestella/forward-connection.sh"))
                        .contains("--tcp-editor"));
                provStateContent.set(Files.readString(ga.resolve("var/lib/orchestella/provision/state")));
                readyUnitContent.set(Files.readString(
                        ga.resolve("etc/systemd/system/orchestella-systemd-ready.service")));
                instanceUserContent.set(Files.readString(ga.resolve("etc/orchestella/instance-user")));
                bundleVersionContent.set(Files.readString(
                        ga.resolve("etc/orchestella/feature-bundle-version")));
                sourcesListContent.set(Files.readString(ga.resolve("etc/apt/sources.list")));
                profilectlStaged.set(Files.isRegularFile(ga.resolve("usr/local/lib/orchestella/profilectl")));
                inputsJsonStaged.set(Files.isRegularFile(ga.resolve("usr/local/lib/orchestella/inputs.json")));
                assertTrue(Files.isRegularFile(ga.resolve("etc/orchestella/.provision-chpasswd")));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            writeValidExt4Magic(spec.ubd0Path(), 4L * 1024L * 1024L * 1024L);
            String okLine = extractSuccessTokenFromScript(provisionScript.get());
            return new FakeProvisionProcess(0, okLine + "\n", false, true);
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                registry,
                debianToolchainStager(),
                path -> 8L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        String signedMirror = "deb https://mirrors.tuna.tsinghua.edu.cn/debian/ trixie main\n";
        UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        bundle,
                        "orchdev",
                        "orch-pass-1",
                        true,
                        "sources.list",
                        signedMirror.getBytes(StandardCharsets.UTF_8));

        UmlInstanceRootfsProvisioner.ProvisionRequest request =
                new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-deb-feat",
                        "gen-deb-feat",
                        targetVolume,
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-debian",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "debian",
                                "13",
                                seedTar,
                                null,
                                null,
                                sha,
                                tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec);

        provisioner.provision(request);
        assertTrue(profilectlStaged.get());
        assertTrue(inputsJsonStaged.get());
        assertEquals("version=2\nstatus=ready\nruntime=uml\n", provStateContent.get());
        assertTrue(readyUnitContent.get().contains("runtime=uml"));
        assertEquals("orchdev\n", instanceUserContent.get());
        assertEquals("sha256=" + bundle.bundleSha256() + "\n", bundleVersionContent.get());
        assertEquals(signedMirror, sourcesListContent.get());
        String script = provisionScript.get();
        assertTrue(script.contains("useradd -m -s /bin/bash 'orchdev'"));
        assertTrue(script.contains("chpasswd"));
        assertTrue(script.contains("99-orchestella-user"));
        assertTrue(script.contains("NOPASSWD:ALL"));
        assertTrue(script.contains("chmod 0700 /mnt/target/var/lib/orchestella/features"));
        assertTrue(script.contains("chmod 0600 /mnt/target/etc/orchestella/instance-user"));
        assertTrue(script.contains("cp /guest-assets/usr/local/lib/orchestella/profilectl"));
        assertTrue(script.contains("cp /guest-assets/etc/apt/sources.list /mnt/target/etc/apt/sources.list"));
    }

    @Test
    public void provisionsUbuntu2404FullProfileWithTarGzNativeInitAndBackupOfDeb822Sources()
            throws Exception {
        Path workDir = tempFolder.newFolder("ubuntu-full").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-ubu.raw");
        Path seedTar = Files.createFile(workDir.resolve("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"));
        byte[] tarBytes = "SYNTHETIC_UBUNTU_TAR_GZ_PAYLOAD".getBytes(StandardCharsets.UTF_8);
        Files.write(seedTar, tarBytes);
        String sha = sha256(tarBytes);

        GuestFeatureBundleExtractor.Bundle bundle = GuestInitTestFixture.loadFeatureBundle();

        AtomicReference<String> provisionScript = new AtomicReference<>();
        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            Path stageDir = spec.ephemeralRootDir();
            try {
                provisionScript.set(Files.readString(stageDir.resolve("um-command.sh")));
                assertEquals(
                        "deb http://ports.ubuntu.com/ubuntu-ports/ noble main restricted universe multiverse\n",
                        Files.readString(stageDir.resolve("guest-assets/etc/apt/sources.list")));
                assertFalse(Files.readString(stageDir.resolve("guest-assets/etc/orchestella/forward-connection.sh"))
                        .contains("--tcp-editor"));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            writeValidExt4Magic(spec.ubd0Path(), 4L * 1024L * 1024L * 1024L);
            String okLine = extractSuccessTokenFromScript(provisionScript.get());
            return new FakeProvisionProcess(0, okLine + "\n", false, true);
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 8L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        String ubuntuSources =
                "deb http://ports.ubuntu.com/ubuntu-ports/ noble main restricted universe multiverse\n";
        UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        bundle,
                        "orchdev",
                        "orch-pass-u",
                        true,
                        "sources.list",
                        ubuntuSources.getBytes(StandardCharsets.UTF_8));

        UmlInstanceRootfsProvisioner.ProvisionRequest request =
                new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-ubu",
                        "gen-ubu",
                        targetVolume,
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu",
                                "24.04",
                                seedTar,
                                null,
                                null,
                                sha,
                                tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        UmlInstanceRootfsProvisioner.DEFAULT_DEBIAN_PROVISION_TIMEOUT_MS,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec);

        UmlInstanceRootfsProvisioner.ProvisionReceipt receipt = provisioner.provision(request);
        assertEquals("ubuntu", receipt.distroId());
        String script = provisionScript.get();
        assertTrue(script.contains("\"$BB\" zcat "));
        assertFalse(script.contains("LABEL=cloudimg-rootfs"));
        assertFalse(script.contains("orchestella-uml-hardware.conf"));
        assertTrue(script.contains("/mnt/target/var/lib/orchestella/apt-backup"));
        assertTrue(script.contains("ubuntu.sources"));
        assertTrue(script.contains("/mnt/target/etc/machine-id"));
        assertTrue(script.contains("/mnt/target/var/lib/dbus/machine-id"));
        assertTrue(script.contains("verify_init"));

        // Wrong compression suffix (.tar.xz for TAR_GZ Ubuntu profile) must fail closed.
        Path wrongFormat = workDir.resolve("ubuntu-24.04.5-uml-arm64-rootfs.tar.xz");
        Files.write(wrongFormat, tarBytes);
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-ubu-badfmt",
                        "gen-ubu-badfmt",
                        volumesDir.resolve("bad-ubu.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", wrongFormat, null, null, sha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec)));
    }

    @Test
    public void rejectsInsecureAptMirrorAndUnsafeUsernameBeforeTouchingDisk() {
        byte[] trustedBypass = "deb [trusted=yes] https://example.com/debian trixie main\n"
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(
                IllegalArgumentException.class,
                () -> new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, "orchdev", null, false, "sources.list", trustedBypass));

        byte[] allowInsecure = "Acquire::AllowInsecureRepositories \"true\";\n"
                .getBytes(StandardCharsets.UTF_8);
        assertThrows(
                IllegalArgumentException.class,
                () -> new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, "orchdev", null, false, "sources.list", allowInsecure));

        assertThrows(
                IllegalArgumentException.class,
                () -> new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, "../root", null, false, null, null));

        // Official signed http://deb.debian.org fallback generated by DistroMirrorProvisioner must remain valid.
        byte[] officialFallback = "deb http://deb.debian.org/debian/ trixie main\n"
                .getBytes(StandardCharsets.UTF_8);
        UmlInstanceRootfsProvisioner.GuestProvisionSpec validSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, "orchdev", null, false, "sources.list", officialFallback);
        assertTrue(validSpec.hasOrdinaryUser());
        assertTrue(validSpec.hasMirrorConfig());
    }

    @Test
    public void rejectsUnsupportedArchiveFormatAndFastProfileDebianWithoutTouchingTarget()
            throws Exception {
        Path workDir = tempFolder.newFolder("deb-reject").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path badArchive = workDir.resolve("debian-13-rootfs.zip");
        byte[] bytes = "NOT_A_TAR".getBytes(StandardCharsets.UTF_8);
        Files.write(badArchive, bytes);
        String sha = sha256(bytes);

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(0, "", false, true),
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 8L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-deb-bad",
                        "g1",
                        volumesDir.resolve("bad.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-debian",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "debian", "13", badArchive, null, null, sha, bytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/k",
                        "/s",
                        runtimeDir,
                        new Object(),
                        (i, g) -> true,
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64)));
    }

    @Test
    public void provisionsArchWithNativeLibarchiveAndFreshInstanceAccounts() throws Exception {
        Path workDir = tempFolder.newFolder("arch").toPath();
        Path seed = workDir.resolve("ArchLinuxARM-aarch64.tar.gz");
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(seed))) {
            gzip.write(new byte[1024]);
        }
        Path volume = workDir.resolve("arch.raw");
        long capacity = 8L * 1024L * 1024L * 1024L;
        AtomicReference<String> machineId = new AtomicReference<>();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    Path stage = spec.ephemeralRootDir();
                    String script = Files.readString(stage.resolve("um-command.sh"));
                    assertTrue(script.contains("/usr/bin/bsdtar --numeric-owner"));
                    assertTrue(script.contains("mount -t hostfs -o ro,"));
                    assertTrue(script.contains("/usr/bin/userdel -r alarm"));
                    assertTrue(script.contains("/usr/bin/usermod -p '!' root"));
                    assertTrue(script.contains("sshd.service sshd.socket"));
                    assertTrue(script.contains("/usr/bin/useradd -m -s /bin/bash"));
                    assertTrue(script.contains("/usr/bin/chpasswd"));
                    assertFalse(script.contains("/etc/apt"));
                    assertFalse(Files.exists(stage.resolve("guest-assets/etc/pacman.conf")));
                    assertTrue(Files.isRegularFile(stage.resolve(
                            "guest-assets/etc/systemd/system/orchestella-guest-agent.service")));
                    String newId = Files.readString(stage.resolve("guest-assets/etc/machine-id")).trim();
                    assertTrue(newId.matches("[0-9a-f]{32}"));
                    if (machineId.get() != null) {
                        assertFalse(machineId.get().equals(newId));
                    }
                    machineId.set(newId);
                    writeValidExt4Magic(spec.ubd0Path(), capacity);
                    return new FakeProvisionProcess(
                            0,
                            "ORCHESTELLA_PROVISION_STEP=stage1_bsdtar\r\n"
                                    + "ORCHESTELLA_PROVISION_STEP=bind_and_stage2\r\n"
                                    + "ORCHESTELLA_PROVISION_STEP=syncing\r\n"
                                    + extractSuccessTokenFromScript(script) + "\n",
                            false,
                            true);
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        var guestSpec = new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                null, "operator", "test-value", false, null, null);

        var phases = new ArrayList<UmlInstanceRootfsProvisioner.ProvisionPhase>();
        var receipt = provisioner.provision(
                archRequest(workDir, seed, volume, capacity, "arch-1", (id, gen) -> true, guestSpec),
                phases::add);
        assertEquals("arch", receipt.distroId());
        assertEquals(sha256File(seed), receipt.rootfsSha256());
        assertEquals(
                List.of(
                        UmlInstanceRootfsProvisioner.ProvisionPhase.VERIFYING_SEED,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.CHECKING_STORAGE,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.STAGING_TOOLS,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.BOOTSTRAPPING_EXTRACTOR,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.EXTRACTING,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.SYNCING,
                        UmlInstanceRootfsProvisioner.ProvisionPhase.PUBLISHED),
                phases);
        provisioner.provision(archRequest(
                workDir, seed, workDir.resolve("other.raw"), capacity, "arch-2",
                (id, gen) -> true, guestSpec));
    }

    @Test
    public void archPreflightSeparatesGuestUpgradeRoomFromHostStorage() throws Exception {
        Path workDir = tempFolder.newFolder("arch-capacity").toPath();
        Path seed = Files.writeString(workDir.resolve("arch.tar.gz"), "FAKE_ARCH_TAR");
        Path volume = workDir.resolve("arch.raw");
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> { throw new AssertionError("preflight must refuse before spawn"); },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 3L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);
        long gib = 1024L * 1024L * 1024L;

        var guest = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(archRequest(
                        workDir, seed, volume, 2 * gib, "guest-small", (id, gen) -> true, null)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_INSUFFICIENT_SPACE, guest.reason());
        assertTrue(guest.getMessage().contains("upgrade"));
        var host = assertThrows(StorageContract.InsufficientStorageException.class,
                () -> provisioner.provision(archRequest(
                        workDir, seed, volume, 8 * gib, "host-small", (id, gen) -> true, null)));
        assertTrue(host.requiredBytes() > 6 * gib);
        assertTrue(host.requiredBytes() < 8 * gib);
        assertFalse(Files.exists(volume));
        assertFalse(Files.exists(workDir.resolve("runtime")));
    }

    @Test
    public void cancellingArchAssemblyStopsTheGuestAndPreservesTheVolumeBeingReplaced() throws Exception {
        Path workDir = tempFolder.newFolder("arch-cancel").toPath();
        Path seed = Files.writeString(workDir.resolve("arch.tar.gz"), "FAKE_ARCH_TAR");
        Path volume = workDir.resolve("existing.raw");
        writeValidExt4Magic(volume, 4096L);
        byte[] original = Files.readAllBytes(volume);
        AtomicBoolean current = new AtomicBoolean(true);
        var runningGuest = new FakeProvisionProcess(0, "started\n", true, true);
        var registry = new UmlRootReservationRegistry();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    current.set(false);
                    return runningGuest;
                },
                registry,
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(UmlInstanceRootfsProvisioner.REASON_STALE_GENERATION,
                () -> provisioner.provision(archRequest(
                        workDir, seed, volume, 8L * 1024L * 1024L * 1024L, "cancelled",
                        (id, gen) -> current.get(), null, true)));
        assertFalse(runningGuest.isAlive());
        assertFalse(registry.isReserved(volume));
        assertArrayEquals(original, Files.readAllBytes(volume));
        assertFalse(Files.exists(workDir.resolve("existing.raw.provision-cancelled.part")));
        assertFalse(Files.exists(workDir.resolve("runtime/uml-provision-stage-cancelled")));
    }

    @Test
    public void archAssemblyRequiresAnAuthorizedQaCandidate() throws Exception {
        Path workDir = tempFolder.newFolder("arch-gate").toPath();
        Path seed = Files.writeString(workDir.resolve("arch.tar.gz"), "FAKE_ARCH_TAR");
        Path volume = workDir.resolve("arch.raw");
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    throw new AssertionError("an unauthorized Arch candidate must not be assembled");
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        var refused = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(archRequest(
                        workDir, seed, volume, 8L * 1024L * 1024L * 1024L, "unauthorized",
                        (id, gen) -> true, null, false, false)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_DISTRO_REFUSED, refused.reason());
        assertFalse(Files.exists(volume));
    }

    @Test
    public void rpmAssemblyRequiresNativeInitFromTheStagedSeedWithoutPackageTransactions() throws Exception {
        for (String distroId : List.of("almalinux", "rocky", "fedora")) {
            Path workDir = tempFolder.newFolder("rpm-" + distroId).toPath();
            Path seed = Files.writeString(workDir.resolve(distroId + "-seed.tar.gz"), "FAKE_RPM_TAR");
            AtomicReference<String> script = new AtomicReference<>();
            UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                    (spec, cols, rows) -> {
                        Path stageDir = spec.ephemeralRootDir();
                        String generated = Files.readString(stageDir.resolve("um-command.sh"));
                        script.set(generated);
                        assertTrue(Files.isRegularFile(stageDir.resolve("guest-assets/etc/machine-id")));
                        String network = Files.readString(stageDir.resolve(
                                "guest-assets/etc/systemd/system/orchestella-uml-network.service"));
                        assertTrue(network.contains("Requires=orchestella-uml-creds.service"));
                        assertTrue(network.contains("After=orchestella-uml-creds.service network-pre.target"));
                        for (String directive : List.of("DefaultDependencies=no", "Conflicts=shutdown.target",
                                "Before=shutdown.target")) {
                            assertEquals(distroId.equals("fedora"), network.lines().anyMatch(directive::equals));
                        }
                        writeValidExt4Magic(spec.ubd0Path(), 8L * 1024L * 1024L * 1024L);
                        return new FakeProvisionProcess(
                                0, extractSuccessTokenFromScript(generated) + "\n", false, true);
                    },
                    new UmlRootReservationRegistry(),
                    debianToolchainStager(),
                    path -> 16L * 1024L * 1024L * 1024L,
                    FIXED_CLOCK);

            provisioner.provision(rpmRequest(
                    distroId, workDir, seed, workDir.resolve(distroId + ".raw"),
                    8L * 1024L * 1024L * 1024L, "rpm-" + distroId, (id, gen) -> true));

            String generated = script.get();
            assertTrue(distroId, generated.contains("ORCHESTELLA_PROVISION_STEP=stage1_gnutar"));
            // The bootstrap must carry the glibc loader closure of the distro's own tar.
            assertTrue(distroId, generated.contains("usr/lib64/libselinux.so.*"));
            assertTrue(distroId, generated.contains("usr/lib64/libc.so.*"));
            // Fedora 45 builds libselinux against libsepol.so.2 and libgcc_s; without them the
            // chrooted GNU tar cannot start (found on device 2026-12-01).
            assertTrue(distroId, generated.contains("usr/lib64/libsepol.so.*"));
            // libgcc_s.so.1 links to libgcc_s-16-*.so.1, so the family glob is required.
            assertTrue(distroId, generated.contains("usr/lib64/libgcc_s*"));
            assertTrue(distroId, generated.contains("usermod -p '!' root"));
            assertTrue(distroId, generated.contains("var/lib/rpm/rpmdb.sqlite"));
            assertTrue(distroId, generated.contains("test -x /sbin/init"));
            assertFalse(distroId, generated.contains("dnf install"));
            // The shared RPM guest accepts either RPM database location and either dnf5
            // repository directory, so Fedora 45 never needs a separate script branch.
            assertTrue(distroId, generated.contains("/mnt/target/usr/lib/sysimage/rpm/rpmdb.sqlite"));
            assertTrue(distroId, generated.contains("/mnt/target/etc/yum.repos.d"));
            assertTrue(distroId, generated.contains("/mnt/target/usr/share/dnf5/repos.d"));
            assertTrue(distroId, generated.contains("verify_dnf_repos"));
        }
    }

    @Test
    public void fedoraPayloadBudgetRaisesHostStorageAboveTheRockyFloor() throws Exception {
        Path workDir = tempFolder.newFolder("rpm-fedora-budget").toPath();
        Path seed = Files.writeString(workDir.resolve("fedora-seed.tar.gz"), "FAKE_RPM_TAR");
        Path volume = workDir.resolve("fedora.raw");
        long gib = 1024L * 1024L * 1024L;
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> { throw new AssertionError("preflight must refuse before spawn"); },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 5L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        // 600 MiB of Fedora payload + 512 MiB metadata + the 4 GiB upgrade reserve exceed a
        // 5 GiB host budget, while Rocky's 280 MiB block still fits inside it.
        var host = assertThrows(StorageContract.InsufficientStorageException.class,
                () -> provisioner.provision(rpmRequest(
                        "fedora", workDir, seed, volume, 8 * gib, "host-small", (id, gen) -> true)));
        assertTrue(host.requiredBytes() > 5 * gib);
        assertTrue(host.requiredBytes() < 6 * gib);
        assertFalse(Files.exists(volume));
    }

    @Test
    public void rpmAssemblyRefusesACandidateWithoutTheQaAuthorization() throws Exception {
        Path workDir = tempFolder.newFolder("rpm-gate").toPath();
        Path seed = Files.writeString(workDir.resolve("rocky-9.9.tar.gz"), "FAKE_RPM_TAR");
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    throw new AssertionError("an unauthorized RPM candidate must not be assembled");
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        var refused = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(rpmRequest(
                        "rocky", workDir, seed, workDir.resolve("rocky.raw"),
                        8L * 1024L * 1024L * 1024L, "unauthorized", (id, gen) -> true, false)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_DISTRO_REFUSED, refused.reason());
    }

    @Test
    public void rpmBootstrapUsesSinglePassClosureCapturesRealExitCodeAndExcludesSelinuxXattrs()
            throws Exception {
        Path workDir = tempFolder.newFolder("rpm-bootstrap-single-pass").toPath();
        Path seed = Files.writeString(workDir.resolve("fedora-seed.tar.gz"), "FAKE_RPM_TAR");
        AtomicReference<String> script = new AtomicReference<>();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    String generated = Files.readString(spec.ephemeralRootDir().resolve("um-command.sh"));
                    script.set(generated);
                    writeValidExt4Magic(spec.ubd0Path(), 8L * 1024L * 1024L * 1024L);
                    return new FakeProvisionProcess(
                            0, extractSuccessTokenFromScript(generated) + "\n", false, true);
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        provisioner.provision(rpmRequest(
                "fedora", workDir, seed, workDir.resolve("fedora.raw"),
                8L * 1024L * 1024L * 1024L, "rpm-single-pass", (id, gen) -> true));

        String generated = script.get();
        int fnStart = generated.indexOf("bootstrap_gnutar() {");
        assertTrue("missing bootstrap_gnutar function", fnStart >= 0);
        int fnEnd = generated.indexOf("\n}\n", fnStart);
        assertTrue("unterminated bootstrap_gnutar function", fnEnd > fnStart);
        String bootstrapBody = generated.substring(fnStart, fnEnd);

        int tarPasses = 0;
        int searchFrom = 0;
        String tarPipe = "stream_tar | \"$BB\" tar";
        while ((searchFrom = bootstrapBody.indexOf(tarPipe, searchFrom)) >= 0) {
            tarPasses++;
            searchFrom += tarPipe.length();
        }
        assertEquals("bootstrap_gnutar must extract the closure in a single tar pass", 1, tarPasses);
        assertTrue("single-pass closure must include libgcc_s*",
                bootstrapBody.contains("\"${prefix}usr/lib64/libgcc_s*\""));
        assertTrue("bootstrap check must capture the real exit code",
                generated.contains("bs_rc=$?"));
        assertTrue("bootstrap failure must propagate bs_rc",
                generated.contains("fail_prov gnutar_bootstrap \"$bs_rc\""));
        assertFalse("bootstrap failure must not hardcode exit code 1",
                generated.contains("fail_prov gnutar_bootstrap 1"));
        assertTrue("stage2 extraction must gate security.selinux exclusion on kernel SELinux LSM",
                generated.contains("selinux_xattr_opt='--xattrs-exclude=security.selinux'")
                        && generated.contains("/sys/fs/selinux")
                        && generated.contains("/sys/kernel/security/lsm")
                        && generated.contains("$selinux_xattr_opt"));
    }

    @Test
    public void rpmProvisioningNeverWritesAptMirrorConfigEvenWhenGuestSpecCarriesOne()
            throws Exception {
        byte[] aptMirror = "deb https://mirrors.example.com/debian/ trixie main\n"
                .getBytes(StandardCharsets.UTF_8);
        UmlInstanceRootfsProvisioner.GuestProvisionSpec mirrorSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, null, null, false, "sources.list", aptMirror);

        for (String distroId : List.of("almalinux", "rocky", "fedora", "opensuse")) {
            Path workDir = tempFolder.newFolder("rpm-no-apt-" + distroId).toPath();
            Path seed = Files.writeString(workDir.resolve(distroId + "-seed.tar.gz"), "FAKE_RPM_TAR");
            AtomicReference<String> script = new AtomicReference<>();
            AtomicBoolean aptStaged = new AtomicBoolean(false);
            UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                    (spec, cols, rows) -> {
                        Path stageDir = spec.ephemeralRootDir();
                        aptStaged.set(Files.exists(stageDir.resolve("guest-assets/etc/apt")));
                        String generated = Files.readString(stageDir.resolve("um-command.sh"));
                        script.set(generated);
                        writeValidExt4Magic(spec.ubd0Path(), 8L * 1024L * 1024L * 1024L);
                        return new FakeProvisionProcess(
                                0, extractSuccessTokenFromScript(generated) + "\n", false, true);
                    },
                    new UmlRootReservationRegistry(),
                    debianToolchainStager(),
                    path -> 16L * 1024L * 1024L * 1024L,
                    FIXED_CLOCK);

            provisioner.provision(rpmRequest(
                    distroId, workDir, seed, workDir.resolve(distroId + ".raw"),
                    8L * 1024L * 1024L * 1024L, "rpm-no-apt-" + distroId,
                    (id, gen) -> true, true, mirrorSpec));

            assertFalse(distroId + " must not stage guest-assets/etc/apt", aptStaged.get());
            assertFalse(distroId + " script must not touch /etc/apt/", script.get().contains("/etc/apt/"));
        }
    }

    @Test
    public void provisionFailureExtractsOrcProvDetailLinesCleanly() throws Exception {
        Path workDir = tempFolder.newFolder("rpm-prov-detail").toPath();
        Path seed = Files.writeString(workDir.resolve("fedora-seed.tar.gz"), "FAKE_RPM_TAR");
        String guestOutput = String.join("\n",
                "ORCHESTELLA_PROVISION_STEP=stage1_gnutar",
                "ORC_PROV_DETAIL=loader:/usr/bin/tar: error while loading shared libraries: libgcc_s.so.1",
                "ORC_PROV_DETAIL=lib64:libc.so.6,libselinux.so.1",
                "ORCHESTELLA_UML_PROVISION_FAIL step=gnutar_bootstrap rc=127") + "\n";
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(1, guestOutput, false, true),
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        var failure = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(rpmRequest(
                        "fedora", workDir, seed, workDir.resolve("fedora.raw"),
                        8L * 1024L * 1024L * 1024L, "rpm-detail", (id, gen) -> true)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_GUEST_FAILED, failure.reason());
        assertTrue("expected failure step and ORC_PROV_DETAIL in diagnostic: " + failure.getMessage(),
                failure.getMessage().contains(
                        "ORCHESTELLA_UML_PROVISION_FAIL step=gnutar_bootstrap rc=127 "
                                + "[loader:/usr/bin/tar: error while loading shared libraries: libgcc_s.so.1 "
                                + "| lib64:libc.so.6,libselinux.so.1]"));
    }

    @Test
    public void opensuseAssemblyVerifiesZypperConfigReposRpmdbAndExt4FstabWithoutPackageTransactions()
            throws Exception {
        Path workDir = tempFolder.newFolder("rpm-opensuse").toPath();
        Path seed = Files.writeString(
                workDir.resolve("openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz"),
                "FAKE_OPENSUSE_TAR");
        AtomicReference<String> script = new AtomicReference<>();
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    Path stageDir = spec.ephemeralRootDir();
                    String generated = Files.readString(stageDir.resolve("um-command.sh"));
                    script.set(generated);
                    assertTrue(Files.isRegularFile(stageDir.resolve("guest-assets/etc/machine-id")));
                    assertFalse(Files.exists(stageDir.resolve("guest-assets/etc/apt")));
                    writeValidExt4Magic(spec.ubd0Path(), 8L * 1024L * 1024L * 1024L);
                    return new FakeProvisionProcess(
                            0, extractSuccessTokenFromScript(generated) + "\n", false, true);
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        UmlInstanceRootfsProvisioner.ProvisionReceipt receipt = provisioner.provision(rpmRequest(
                "opensuse", workDir, seed, workDir.resolve("opensuse.raw"),
                8L * 1024L * 1024L * 1024L, "rpm-opensuse", (id, gen) -> true));

        assertEquals("opensuse", receipt.distroId());
        assertEquals("16.1", receipt.distroVersion());
        String generated = script.get();
        assertTrue(generated.contains("ORCHESTELLA_PROVISION_STEP=stage1_gnutar"));
        assertTrue(generated.contains("usr/lib64/libselinux.so.*"));
        assertTrue(generated.contains("usr/lib64/libc.so.*"));
        assertTrue(generated.contains("usr/lib64/libsepol.so.*"));
        assertTrue(generated.contains("usr/lib64/libgcc_s*"));
        assertTrue(generated.contains("selinux_xattr_opt='--xattrs-exclude=security.selinux'"));
        assertTrue(generated.contains("/sys/fs/selinux"));
        assertTrue(generated.contains("/sys/kernel/security/lsm"));
        assertTrue(generated.contains("$selinux_xattr_opt"));
        assertTrue(generated.contains("test -x /sbin/init"));
        assertTrue(generated.contains("usermod -p '!' root"));
        assertTrue(generated.contains("/mnt/target/usr/lib/sysimage/rpm/Packages.db"));
        assertTrue(generated.contains("/mnt/target/var/lib/rpm/Packages.db"));
        assertTrue(generated.contains("/mnt/target/etc/zypp/zypp.conf"));
        assertTrue(generated.contains("/mnt/target/usr/etc/zypp/zypp.conf"));
        assertTrue(generated.contains("verify_zypp_config"));
        assertTrue(generated.contains("/mnt/target/etc/zypp/repos.d"));
        assertTrue(generated.contains("/mnt/target/usr/etc/zypp/repos.d"));
        assertTrue(generated.contains("/mnt/target/etc/zypp/services.d"));
        assertTrue(generated.contains("verify_zypp_repos"));
        assertTrue(generated.contains("/mnt/target/var/lib/zypp"));
        assertTrue(generated.contains("/mnt/target/var/cache/zypp"));
        assertTrue(generated.contains("[ ! -s /mnt/target/etc/fstab ]"));
        assertTrue(generated.contains("/dev/ubda / ext4 defaults,noatime 0 0"));
        assertTrue(generated.contains("chmod 0644 /mnt/target/etc/fstab"));
        assertTrue(generated.contains("chmod 0444 /mnt/target/etc/machine-id"));
        assertFalse(generated.contains("zypper install"));
        assertFalse(generated.contains("dnf install"));
        assertFalse(generated.contains("verify_dnf_config"));
        assertFalse(generated.contains("verify_dnf_repos"));
        assertFalse(generated.contains("/etc/apt/"));
    }

    @Test
    public void opensusePayloadBudgetEnforcesUpgradeReserveAndQaAuthorization() throws Exception {
        Path workDir = tempFolder.newFolder("rpm-opensuse-budget").toPath();
        Path seed = Files.writeString(
                workDir.resolve("openSUSE-Leap-16.1-Build3.29-aarch64-uml-rootfs.tar.gz"),
                "FAKE_OPENSUSE_TAR");
        Path volume = workDir.resolve("opensuse.raw");
        long gib = 1024L * 1024L * 1024L;
        long mib = 1024L * 1024L;
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> { throw new AssertionError("preflight must refuse before spawn"); },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 4L * gib,
                FIXED_CLOCK);

        var unauthorized = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(rpmRequest(
                        "opensuse", workDir, seed, volume, 8 * gib, "unauth", (id, gen) -> true, false)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_DISTRO_REFUSED, unauthorized.reason());

        var smallGuest = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class,
                () -> provisioner.provision(rpmRequest(
                        "opensuse", workDir, seed, volume, 4 * gib, "guest-small", (id, gen) -> true)));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_INSUFFICIENT_SPACE, smallGuest.reason());
        assertTrue(smallGuest.getMessage().contains("upgrade"));

        // 192 MiB openSUSE payload + 512 MiB ext4 metadata + 4 GiB upgrade reserve + 16 MiB staging
        // = 4 GiB + 720 MiB, strictly below Rocky's 280 MiB and Fedora's 600 MiB budgets.
        var host = assertThrows(StorageContract.InsufficientStorageException.class,
                () -> provisioner.provision(rpmRequest(
                        "opensuse", workDir, seed, volume, 8 * gib, "host-small", (id, gen) -> true)));
        assertEquals(4 * gib + (192L + 512L + 16L) * mib, host.requiredBytes());
        assertFalse(Files.exists(volume));
    }

    @Test
    public void rejectsUnconvertedDiskImagesWithClearDiagnosticBeforeTouchingTarget() throws Exception {
        Path workDir = tempFolder.newFolder("disk-image-reject").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        AtomicBoolean spawnCalled = new AtomicBoolean(false);
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> {
                    spawnCalled.set(true);
                    return new FakeProvisionProcess(0, "", false, true);
                },
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        for (String imageName : List.of(
                "openSUSE-Leap-16.1-Minimal-VM.aarch64.raw",
                "openSUSE-Leap-16.1-Minimal-VM.aarch64.raw.xz",
                "openSUSE-Leap-16.1-Minimal-VM.aarch64.qcow2",
                "openSUSE-Leap-16.1-DVD-aarch64.iso",
                "disk.qcow2.gz",
                "disk.img",
                "disk.vmdk",
                "disk.vhdx")) {
            Path diskImage = Files.writeString(workDir.resolve(imageName), "UNCONVERTED_IMAGE");
            Path volume = volumesDir.resolve(imageName + ".target");
            var failure = assertThrows(
                    UmlInstanceRootfsProvisioner.ProvisionException.class,
                    () -> provisioner.provision(rpmRequest(
                            "opensuse", workDir, diskImage, volume,
                            8L * 1024L * 1024L * 1024L, "img-reject", (id, gen) -> true)));
            assertEquals(imageName,
                    UmlInstanceRootfsProvisioner.REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                    failure.reason());
            assertTrue(imageName + " message: " + failure.getMessage(),
                    failure.getMessage().contains("unconverted disk image '" + imageName + "'"));
            assertTrue(imageName + " message: " + failure.getMessage(),
                    failure.getMessage().contains("convert to a verified .tar.gz/.tar.xz rootfs archive first"));
            assertFalse(Files.exists(volume));
        }
        assertFalse(spawnCalled.get());
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest rpmRequest(
            String distroId,
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard) throws Exception {
        return rpmRequest(distroId, workDir, seed, volume, capacity, generation, guard, true, null);
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest rpmRequest(
            String distroId,
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard,
            boolean candidateValidationAllowed) throws Exception {
        return rpmRequest(
                distroId, workDir, seed, volume, capacity, generation, guard, candidateValidationAllowed, null);
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest rpmRequest(
            String distroId,
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard,
            boolean candidateValidationAllowed,
            UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec) throws Exception {
        return new UmlInstanceRootfsProvisioner.ProvisionRequest(
                distroId + "-fixture",
                generation,
                volume,
                capacity,
                "qa-uml-" + distroId,
                new UmlInstanceRootfsProvisioner.SeedInput(
                        distroId,
                        "fedora".equals(distroId) ? "45"
                                : ("opensuse".equals(distroId) ? "16.1" : "9.9"),
                        seed,
                        null,
                        null,
                        sha256File(seed),
                        Files.size(seed)),
                UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                null,
                "/k",
                "/s",
                workDir.resolve("runtime"),
                new Object(),
                guard,
                null,
                5_000L,
                500L,
                500L,
                500L,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                guestSpec,
                candidateValidationAllowed);
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest archRequest(
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard,
            UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec) throws Exception {
        return archRequest(workDir, seed, volume, capacity, generation, guard, guestSpec, false);
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest archRequest(
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard,
            UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec,
            boolean replaceExplicitly) throws Exception {
        return archRequest(
                workDir, seed, volume, capacity, generation, guard, guestSpec, replaceExplicitly, true);
    }

    private static UmlInstanceRootfsProvisioner.ProvisionRequest archRequest(
            Path workDir,
            Path seed,
            Path volume,
            long capacity,
            String generation,
            UmlInstanceRootfsProvisioner.GenerationGuard guard,
            UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec,
            boolean replaceExplicitly,
            boolean candidateValidationAllowed) throws Exception {
        return new UmlInstanceRootfsProvisioner.ProvisionRequest(
                "arch-fixture",
                generation,
                volume,
                capacity,
                "qa-uml-arch",
                new UmlInstanceRootfsProvisioner.SeedInput(
                        "arch", "2026-10", seed, null, null, sha256File(seed), Files.size(seed)),
                replaceExplicitly ? UmlInstanceRootfsProvisioner.ProvisionMode.REPLACE_EXPLICIT
                        : UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                replaceExplicitly ? "test an explicit migration" : null,
                "/k",
                "/s",
                workDir.resolve("runtime"),
                new Object(),
                guard,
                null,
                5_000L,
                500L,
                500L,
                500L,
                UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                guestSpec,
                candidateValidationAllowed);
    }

    private UmlInstanceRootfsProvisioner.ProvisionRequest baseRequest(
            String instanceId,
            String generation,
            Path targetVolume,
            Path tarPath,
            String tarSha,
            long tarSize,
            Path seedDir,
            Path sidecar,
            Path runtimeDir,
            UmlInstanceRootfsProvisioner.ProvisionMode mode,
            String migrationReason) {
        return new UmlInstanceRootfsProvisioner.ProvisionRequest(
                instanceId,
                generation,
                targetVolume,
                StorageContract.MIN_ROOT_VOLUME_BYTES,
                "qa-uml-alpine",
                new UmlInstanceRootfsProvisioner.SeedInput(
                        "alpine", "3.22.2", tarPath, seedDir, sidecar, tarSha, tarSize),
                mode,
                migrationReason,
                "/k",
                "/s",
                runtimeDir,
                new Object(),
                (i, g) -> true,
                null,
                5_000L,
                500L,
                500L,
                500L);
    }

    private static UmlInstanceRootfsProvisioner.ToolchainStager noopToolchainStager() {
        return stageDir -> {
            Files.createDirectories(stageDir.resolve("sbin"));
            Files.createDirectories(stageDir.resolve("etc"));
            Files.createDirectories(stageDir.resolve("bin"));
            Files.writeString(stageDir.resolve("sbin/mkfs.ext4"), "stub-mkfs");
            Files.writeString(stageDir.resolve("etc/mke2fs.conf"), "[defaults]\n");
            Files.writeString(stageDir.resolve("bin/busybox"), "stub-busybox");
        };
    }

    private static UmlInstanceRootfsProvisioner.ToolchainStager debianToolchainStager() {
        return stageDir -> {
            noopToolchainStager().stageInto(stageDir);
            Files.createDirectories(stageDir.resolve("opt/droidlayer"));
            Files.writeString(stageDir.resolve("opt/droidlayer/guest-agent"), "stub-guest-agent");
        };
    }

    private static void writeValidExt4Magic(Path target, long sizeBytes) {
        try {
            try (var ch = Files.newByteChannel(
                    target,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE)) {
                ch.position(0x438);
                ch.write(java.nio.ByteBuffer.wrap(new byte[] {0x53, (byte) 0xEF}));
                ch.position(sizeBytes - 1L);
                ch.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static String extractSuccessTokenFromScript(String script) {
        for (String line : script.split("\n")) {
            int idx = line.indexOf("ORCHESTELLA_UML_PROVISION_OK ");
            if (idx >= 0) {
                return line.substring(idx).replace("\\n'", "").trim();
            }
        }
        throw new AssertionError("missing success marker in provision script");
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static void assertReason(String expectedReason, ThrowingAction action) {
        UmlInstanceRootfsProvisioner.ProvisionException failure =
                assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class, action::run);
        assertEquals(expectedReason, failure.reason());
    }

    @Test
    public void alpineRejectsTarXzAndDebianTerminalIntegrationIncludesSystemdOsc() throws Exception {
        Path work = tempFolder.newFolder("archive-and-script").toPath();
        Path volume = work.resolve("alpine.raw");
        Path runtimeDir = Files.createDirectories(work.resolve("rt"));
        Path xzSeed = work.resolve("alpine-minirootfs.tar.xz");
        byte[] bytes = "fake-alpine-xz".getBytes(StandardCharsets.UTF_8);
        Files.write(xzSeed, bytes);

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                (spec, cols, rows) -> new FakeProvisionProcess(0, "", false, true),
                new UmlRootReservationRegistry(),
                noopToolchainStager(),
                path -> 4L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        assertReason(UmlInstanceRootfsProvisioner.REASON_UNSUPPORTED_ARCHIVE_FORMAT, () ->
                provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-alpine-xz",
                        "gen-1",
                        volume,
                        StorageContract.MIN_ROOT_VOLUME_BYTES,
                        "qa-uml-alpine",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "alpine", "3.22.2", xzSeed, null, null, sha256(bytes), bytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/tmp/kernel",
                        "/tmp/stub",
                        runtimeDir,
                        new Object(),
                        (i, g) -> true,
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L)));

        String termLoader = UmlPersistentGuestScripts.debianTerminalIntegrationScript();
        // W03-01: /etc/profile.d only carries a thin loader; the readiness probe moved into the
        // single authoritative hook so all seven systemd distributions share one implementation.
        assertTrue(termLoader.contains("20-orchestella-terminal-integration.sh"));
        assertFalse("the profile entry point must not keep a second stub",
                termLoader.contains("133;O"));
        String canonicalHook = UmlGuestShellAssets.terminalIntegration();
        assertTrue(canonicalHook.contains("133;O;orchestella=systemd-ready"));
        assertTrue(canonicalHook.contains("/run/orchestella/systemd-ready"));
        String netScript = UmlPersistentGuestScripts.debianUmlNetworkScript();
        assertFalse(netScript.contains("[ ! -s /etc/resolv.conf ]"));
    }

    @Test
    public void alpineGuestProvisionSpecRejectsAllowUntrustedAndStagesSignedRepositoriesOnBothProfiles()
            throws Exception {
        assertThrows(
                IllegalArgumentException.class,
                () -> new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null,
                        null,
                        null,
                        false,
                        "repositories",
                        "https://dl-cdn.alpinelinux.org/alpine/v3.22/main --allow-untrusted\n"
                                .getBytes(StandardCharsets.UTF_8)));

        byte[] officialRepoBytes =
                ("https://dl-cdn.alpinelinux.org/alpine/v3.22/main\n"
                                + "https://dl-cdn.alpinelinux.org/alpine/v3.22/community\n")
                        .getBytes(StandardCharsets.UTF_8);
        UmlInstanceRootfsProvisioner.GuestProvisionSpec alpineSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        null, null, null, false, "repositories", officialRepoBytes);

        for (UmlDistroCapabilityCatalog.KernelProfile profile :
                new UmlDistroCapabilityCatalog.KernelProfile[] {
                    UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64,
                    UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64
                }) {
            Path work = tempFolder.newFolder("alpine-mirror-" + profile.name()).toPath();
            Path volume = work.resolve("alpine.raw");
            Path runtimeDir = Files.createDirectories(work.resolve("rt"));
            Path seed = work.resolve("alpine-minirootfs-3.22.2-aarch64.tar.gz");
            byte[] seedBytes = ("alpine-seed-" + profile.name()).getBytes(StandardCharsets.UTF_8);
            Files.write(seed, seedBytes);

            String[] capturedScript = new String[1];
            byte[][] capturedStagedRepo = new byte[1][];
            UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                    (spec, cols, rows) -> {
                        Path stageDir = spec.ephemeralRootDir();
                        capturedScript[0] = Files.readString(
                                stageDir.resolve("um-command.sh"), StandardCharsets.UTF_8);
                        capturedStagedRepo[0] = Files.readAllBytes(
                                stageDir.resolve("guest-assets/etc/apk/repositories"));
                        writeValidExt4Magic(spec.ubd0Path(), StorageContract.MIN_ROOT_VOLUME_BYTES);
                        String okLine = extractSuccessTokenFromScript(capturedScript[0]);
                        return new FakeProvisionProcess(0, okLine + "\n", false, true);
                    },
                    new UmlRootReservationRegistry(),
                    noopToolchainStager(),
                    path -> 4L * 1024L * 1024L * 1024L,
                    FIXED_CLOCK);

            UmlInstanceRootfsProvisioner.ProvisionReceipt receipt = provisioner.provision(
                    new UmlInstanceRootfsProvisioner.ProvisionRequest(
                            "inst-alp-" + profile.name(),
                            "gen-1",
                            volume,
                            StorageContract.MIN_ROOT_VOLUME_BYTES,
                            "qa-uml-alpine",
                            new UmlInstanceRootfsProvisioner.SeedInput(
                                    "alpine", "3.22.2", seed, null, null, sha256(seedBytes), seedBytes.length),
                            UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                            null,
                            "/tmp/kernel",
                            "/tmp/stub",
                            runtimeDir,
                            new Object(),
                            (i, g) -> true,
                            null,
                            5_000L,
                            500L,
                            500L,
                            500L,
                            profile,
                            alpineSpec));

            assertEquals("alpine", receipt.distroId());
            assertEquals("3.22.2", receipt.distroVersion());
            assertEquals(
                    new String(officialRepoBytes, StandardCharsets.UTF_8),
                    new String(capturedStagedRepo[0], StandardCharsets.UTF_8));
            assertTrue(capturedScript[0].contains("/guest-assets/etc/apk/'repositories'"));
            assertTrue(capturedScript[0].contains("/mnt/target/etc/apk/'repositories'"));

            // Existing assembled volume must be rejected under CREATE_NEW
            assertReason(
                    UmlInstanceRootfsProvisioner.REASON_EXISTING_VOLUME_REQUIRES_EXPLICIT_MIGRATION,
                    () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                            "inst-alp-" + profile.name(),
                            "gen-2",
                            volume,
                            StorageContract.MIN_ROOT_VOLUME_BYTES,
                            "qa-uml-alpine",
                            new UmlInstanceRootfsProvisioner.SeedInput(
                                    "alpine", "3.22.2", seed, null, null, sha256(seedBytes), seedBytes.length),
                            UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                            null,
                            "/tmp/kernel",
                            "/tmp/stub",
                            runtimeDir,
                            new Object(),
                            (i, g) -> true,
                            null,
                            5_000L,
                            500L,
                            500L,
                            500L,
                            profile,
                            alpineSpec)));
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String sha256File(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(path)) {
            int n;
            while ((n = in.read(buf)) != -1) {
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

    private static final class FakeProvisionProcess implements UmlProcessHandle {
        private final int exitCode;
        private final byte[] consoleBytes;
        private final boolean refuseDestroy;
        private volatile boolean alive;

        FakeProvisionProcess(int exitCode, String consoleOutput, boolean initiallyAlive, boolean allowDestroy) {
            this.exitCode = exitCode;
            this.consoleBytes = consoleOutput.getBytes(StandardCharsets.UTF_8);
            this.alive = initiallyAlive;
            this.refuseDestroy = !allowDestroy;
        }

        @Override public long pid() { return 4242L; }
        @Override public boolean isAlive() { return alive; }
        @Override public int waitFor() { return exitCode; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return !alive; }
        @Override public void destroy() { if (!refuseDestroy) alive = false; }
        @Override public void destroyForcibly() { if (!refuseDestroy) alive = false; }
        @Override public OutputStream terminalInput() { return OutputStream.nullOutputStream(); }
        @Override public InputStream terminalOutput() { return new ByteArrayInputStream(consoleBytes); }
        @Override public OutputStream controlInput() { return OutputStream.nullOutputStream(); }
        @Override public InputStream controlOutput() { return InputStream.nullInputStream(); }
        @Override public boolean resizeTerminal(int columns, int rows) { return true; }
        @Override public void closeChannels() {}
    }

    @Test
    public void prepareUserConsoleEnforcesNonRootIdentityWhileQaProbesEnforceUid1000() {
        String console = UmlInstanceRootfsProvisioner.prepareUserConsole("tester");
        assertTrue(console.contains("[ \"$uid\" -gt 0 ] && [ \"$gid\" -gt 0 ] || fail_prov exchange_owner 1"));
        assertFalse(console.contains("-ge 1000"));
    }

    @Test
    public void ordinaryConsoleSetsUpAPrivateExchangeAndRefusesExistingEntries() throws Exception {
        String sh = System.getenv().getOrDefault("ORCHESTELLA_TEST_SH", "/bin/sh");
        assumeTrue(Files.isExecutable(Path.of(sh)) &&
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Path root = tempFolder.newFolder().toPath();
        Path mnt = Files.createDirectory(root.resolve("mnt"));
        Path exchange = mnt.resolve("exchange");
        Files.createDirectories(root.resolve("etc/profile.d"));
        Path assets = Files.createDirectories(root.resolve("assets/etc/profile.d"));
        String console = UmlInstanceRootfsProvisioner.prepareUserConsole("tester")
                .replace("/mnt/target/usr/bin/su", "/bin/sh")
                .replace("/mnt/target/usr/bin/setpriv", "/bin/sh")
                .replace("/mnt/target", ".").replace("/guest-assets", "./assets");
        // Simulate the guest's numeric IDs without root. Keep mkdir, file modes and links real.
        Files.writeString(root.resolve("check.sh"), """
                set -u
                BB=bb
                fail_prov() { echo "$1"; exit 1; }
                bb() {
                    case "$1" in
                        chroot) case "$4:$5" in -u:tester) echo 1102;; -g:tester) echo 1403;; *) return 1;; esac;;
                        chown) [ "$2" = 1102:1403 ] && [ "$3" = ./mnt/exchange ];;
                        stat) case "$4" in ./mnt) printf 0:0:;; *) printf 1102:1403:;; esac; stat -c %a "$4";;
                        *) "$@";;
                    esac
                }
                """ + console);
        ProcessBuilder check = new ProcessBuilder(sh, "check.sh").directory(root.toFile());
        assertEquals(0, check.start().waitFor()); // No user console staged in QA.
        assertFalse(Files.exists(exchange));
        Files.createFile(assets.resolve("00-00-orchestella-user.sh"));
        Files.setPosixFilePermissions(mnt, PosixFilePermissions.fromString("rwxrwxrwx"));
        assertEquals(1, check.start().waitFor());
        assertFalse(Files.exists(exchange));
        Files.setPosixFilePermissions(mnt, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertEquals(0, check.start().waitFor());
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(exchange));
        Files.writeString(exchange.resolve("user-file"), "keep");
        assertEquals(1, check.start().waitFor());
        assertEquals("keep", Files.readString(exchange.resolve("user-file")));
        Files.move(exchange, root.resolve("saved"));
        Files.createSymbolicLink(exchange, Path.of("../saved"));
        assertEquals(1, check.start().waitFor());
        assertEquals("keep", Files.readString(exchange.resolve("user-file")));
        Files.delete(exchange);
        Files.move(mnt, root.resolve("real-mnt"));
        Files.createSymbolicLink(mnt, Path.of("real-mnt"));
        assertEquals(1, check.start().waitFor());
        assertFalse(Files.exists(exchange));
        // Restore real /mnt and verify root uid/gid=0 is rejected while non-root uid/gid=999 passes.
        Files.delete(mnt);
        Files.move(root.resolve("real-mnt"), mnt);
        Files.writeString(root.resolve("check-uid.sh"), """
                set -u
                BB=bb
                fail_prov() { echo "$1"; exit 1; }
                bb() {
                    case "$1" in
                        chroot) case "$4:$5" in -u:tester) echo "${TEST_UID}";; -g:tester) echo "${TEST_GID}";; *) return 1;; esac;;
                        chown) [ "$2" = "${TEST_UID}:${TEST_GID}" ] && [ "$3" = ./mnt/exchange ];;
                        stat) case "$4" in ./mnt) printf 0:0:;; *) printf "${TEST_UID}:${TEST_GID}:";; esac; stat -c %a "$4";;
                        *) "$@";;
                    esac
                }
                """ + console);
        for (String[] ids : new String[][] {{"0", "1403", "1"}, {"1102", "0", "1"}, {"999", "999", "0"}}) {
            ProcessBuilder uidCheck = new ProcessBuilder(sh, "check-uid.sh").directory(root.toFile());
            uidCheck.environment().put("TEST_UID", ids[0]);
            uidCheck.environment().put("TEST_GID", ids[1]);
            assertEquals("uid=" + ids[0] + " gid=" + ids[1], Integer.parseInt(ids[2]), uidCheck.start().waitFor());
            if ("0".equals(ids[2])) {
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(exchange));
                Files.delete(exchange);
            } else {
                assertFalse(Files.exists(exchange));
            }
        }
    }

    @Test
    public void resoluteHardwarePreservesOtherMountsAndRejectsLinks() throws Exception {
        String sh = System.getenv().getOrDefault("ORCHESTELLA_TEST_SH", "/bin/sh");
        assumeTrue(Files.isExecutable(Path.of(sh)));
        Path root = tempFolder.newFolder().toPath();
        Path units = Files.createDirectories(root.resolve("etc/systemd/system"));
        Path fstab = root.resolve("etc/fstab");
        String row = "LABEL=cloudimg-rootfs\t/\t ext4\tdiscard,commit=30,errors=remount-ro\t0 1\n";
        String others = "# " + row + "LABEL=cloudimg-rootfs /data ext4 defaults 0 2\n"
                + "LABEL=cloudimg-rootfs / xfs defaults 0 1\nUUID=other / ext4 defaults 0 1\n";
        Files.writeString(fstab, others + row);
        // Map the initramfs and chroot commands to the local POSIX tools in a disposable tree.
        String script = UmlInstanceRootfsProvisioner.prepareResoluteHardware()
                .replace("\"$BB\" chroot /mnt/target /usr/bin/sed", "sed")
                .replace(" /etc/fstab ||", " ./etc/fstab ||")
                .replace("/mnt/target/etc", "./etc");
        Files.writeString(root.resolve("check.sh"),
                "BB=bb\nbb() { \"$@\"; }\nfail_prov() { echo \"$1\"; exit 1; }\n" + script);
        ProcessBuilder check = new ProcessBuilder(sh, "check.sh").directory(root.toFile());
        assertEquals(0, check.start().waitFor());
        assertEquals(others + row.replace("LABEL=cloudimg-rootfs", "/dev/ubda"), Files.readString(fstab));
        assertTrue(Files.readString(units.resolve("multipathd.service.d/orchestella-uml-hardware.conf"))
                .contains("ConditionPathExists=|/sys/class/misc/device-mapper\n"));
        Files.move(fstab, root.resolve("original"));
        ProcessBuilder link = new ProcessBuilder(sh, "-c",
                "ln -s ../original etc/fstab && test -L etc/fstab").directory(root.toFile());
        // Git Bash can emulate links even when Windows disallows native symlink creation.
        link.environment().put("MSYS", "winsymlinks:lnk");
        assertEquals(0, link.start().waitFor());
        Process result = check.start();
        assertEquals(1, result.waitFor());
        assertEquals("unsafe_fstab", new String(result.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).trim());
    }

    @Test
    public void provisionsUbuntu2604ResoluteQaWithDeb822TmpfsCloudInitMaskAndPersistence()
            throws Exception {
        Path workDir = tempFolder.newFolder("ubuntu-2604-qa").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));
        Path targetVolume = volumesDir.resolve("inst-ubu26.raw");
        Path seedTar = Files.createFile(
                workDir.resolve("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz"));
        byte[] tarBytes = "SYNTHETIC_UBUNTU_2604_TAR_XZ_PAYLOAD".getBytes(StandardCharsets.UTF_8);
        Files.write(seedTar, tarBytes);
        String sha = sha256(tarBytes);

        String resoluteDeb822 = ""
                + "Types: deb\n"
                + "URIs: http://archive.ubuntu.com/ubuntu/\n"
                + "Suites: resolute resolute-updates resolute-backports\n"
                + "Components: main restricted universe multiverse\n"
                + "Architectures: arm64\n"
                + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n\n"
                + "Types: deb\n"
                + "URIs: http://security.ubuntu.com/ubuntu/\n"
                + "Suites: resolute-security\n"
                + "Components: main restricted universe multiverse\n"
                + "Architectures: arm64\n"
                + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n";
        UmlInstanceRootfsProvisioner.GuestProvisionSpec guestSpec =
                new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                        GuestInitTestFixture.loadFeatureBundle(),
                        "orchdev",
                        "orch-pass-u26",
                        true,
                        "ubuntu.sources",
                        resoluteDeb822.getBytes(StandardCharsets.UTF_8));

        AtomicReference<String> provisionScript = new AtomicReference<>();
        AtomicReference<String> markerRef = new AtomicReference<>();
        AtomicReference<Integer> seenMemMb = new AtomicReference<>();
        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            seenMemMb.set(spec.memMb());
            Path stageDir = spec.ephemeralRootDir();
            try {
                provisionScript.set(Files.readString(stageDir.resolve("um-command.sh")));
                markerRef.set(Files.readString(
                        stageDir.resolve("guest-assets/etc/orchestella/provision-marker")));
                assertEquals(
                        resoluteDeb822,
                        Files.readString(stageDir.resolve("guest-assets/etc/apt/ubuntu.sources")));
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            writeValidExt4Magic(spec.ubd0Path(), 4L * 1024L * 1024L * 1024L);
            String okLine = extractSuccessTokenFromScript(provisionScript.get());
            return new FakeProvisionProcess(0, okLine + "\n", false, true);
        };

        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        // A caller's self-consistent synthetic hash is not the signed release pin.
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_SEED_UNVERIFIED,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-ubu26-pub",
                        "gen-ubu26-pub",
                        volumesDir.resolve("pub-ubu26.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seedTar, null, null, sha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        UmlInstanceRootfsProvisioner.DEFAULT_UBUNTU_2604_PROVISION_TIMEOUT_MS,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec,
                        false)));

        // Isolated QA channel provisions with xzcat, 512m tmpfs, cloud-init mask, and Deb822 target path.
        UmlInstanceRootfsProvisioner.ProvisionReceipt receipt =
                provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-ubu26",
                        "gen-ubu26",
                        targetVolume,
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seedTar, null, null, sha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        UmlInstanceRootfsProvisioner.DEFAULT_UBUNTU_2604_PROVISION_TIMEOUT_MS,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec,
                        true));

        assertEquals("ubuntu", receipt.distroId());
        assertEquals("26.04.1", receipt.distroVersion());
        assertEquals(sha, receipt.rootfsSha256());
        assertEquals(Integer.valueOf(1024), seenMemMb.get());

        String script = provisionScript.get();
        assertTrue(script.contains("\"$BB\" xzcat "));
        assertTrue(script.contains("size=512m"));
        assertTrue(script.contains("cloud-init-main.service"));
        assertTrue(script.contains("cloud-init-local.service"));
        assertFalse(script.contains("orchestella-uml-hardware.conf")); // synthetic seed
        var profile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "ubuntu", "26.04.1", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        String pinned = UmlInstanceRootfsProvisioner.buildProvisionGuestScript(
                "inst-ubu26", profile, profile.verdict().expectedSha256(), "volume",
                workDir, seedTar.getFileName().toString(), guestSpec);
        assertTrue(pinned.contains("LABEL=cloudimg-rootfs"));
        assertTrue(pinned.contains("ConditionPathExists=|!/sys/block/ubda"));
        assertTrue(pinned.contains("multipathd /sys/class/misc/device-mapper"));
        assertTrue(pinned.contains("setvtrgb /sys/class/tty/tty0/active"));
        assertTrue(pinned.contains("fail_prov unsafe_fstab"));
        for (var entry : List.of(UmlDistroCapabilityCatalog.VersionedInstall.RESOLUTE,
                UmlDistroCapabilityCatalog.VersionedInstall.FEDORA_45)) {
            var seed = entry.seed();
            var target = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                    seed.id(), seed.version(), UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
            String commands = UmlInstanceRootfsProvisioner.buildProvisionGuestScript(
                    "new-user", target, seed.sha256(), "volume", workDir, seed.rootfsFileName(),
                    new UmlInstanceRootfsProvisioner.GuestProvisionSpec(null, "daemon", "fixture", true, null, null));
            int conflict = commands.indexOf("fail_prov account_conflict");
            assertTrue(conflict > 0 && conflict < commands.indexOf("fail_prov sudo_write"));
            assertTrue(conflict < commands.indexOf("fail_prov chpasswd"));
            assertTrue(commands.contains("00-00-orchestella-user.sh"));
            assertTrue(commands.contains("fail_prov login_tools"));
            assertTrue(commands.indexOf("fail_prov exchange_parent") > commands.indexOf("fail_prov useradd"));
            assertTrue(commands.contains("fail_prov exchange_verify"));
            String root = UmlInstanceRootfsProvisioner.buildProvisionGuestScript(
                    "root", target, seed.sha256(), "volume", workDir, seed.rootfsFileName(),
                    new UmlInstanceRootfsProvisioner.GuestProvisionSpec(null, "root", null, false, null, null));
            assertFalse(root.contains("fail_prov exchange_create"));
        }
        assertTrue(script.contains("rm -rf /mnt/target/var/lib/apt/lists/*"));
        assertTrue(script.contains("cp /guest-assets/etc/apt/ubuntu.sources /mnt/target/etc/apt/sources.list.d/ubuntu.sources"));
        assertTrue(script.contains("verify_init"));
        assertTrue(script.contains("verify_agent"));
        assertTrue(script.contains("verify_usrmerge"));
        assertTrue(script.contains("useradd -m -s /bin/bash 'orchdev'"));

        // Stop/reopen & backup->restore persistence of version/codename/source/digest identity.
        String marker = markerRef.get();
        assertTrue(marker.contains("distro_id=ubuntu\n"));
        assertTrue(marker.contains("distro_version=26.04.1\n"));
        assertTrue(marker.contains("distro_codename=resolute\n"));
        assertTrue(marker.contains("source_file=ubuntu-26.04-server-cloudimg-arm64-root.tar.xz\n"));
        assertTrue(marker.contains("archive_format=TAR_XZ\n"));
        assertTrue(marker.contains("rootfs_sha256=" + sha + "\n"));
        assertTrue(marker.contains("volume_id=" + receipt.volumeId() + "\n"));
        Path reopenedMarker = workDir.resolve("marker-snapshot.txt");
        Files.writeString(reopenedMarker, marker, StandardCharsets.UTF_8);
        Path restoredMarker = workDir.resolve("restored-volume-marker.txt");
        Files.copy(reopenedMarker, restoredMarker);
        assertEquals(marker, Files.readString(restoredMarker, StandardCharsets.UTF_8));

        // Undersized root volume (< 4 GiB) is rejected for Ubuntu 26.04.1.
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_INSUFFICIENT_SPACE,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-ubu26-small",
                        "gen-ubu26-small",
                        volumesDir.resolve("small-ubu26.raw"),
                        2L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seedTar, null, null, sha, tarBytes.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null,
                        "/system/lib/libuml_kernel_full.so",
                        "/system/lib/libuml_stub_full.so",
                        runtimeDir,
                        new Object(),
                        (id, gen) -> true,
                        null,
                        5_000L,
                        500L,
                        500L,
                        500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        guestSpec,
                        true)));
    }

    @Test
    public void rejectsUbuntuCrossVersionAptSuitesMissingSignedByCorruptAndCoexistenceCollisions()
            throws Exception {
        Path workDir = tempFolder.newFolder("ubuntu-coexist").toPath();
        Path volumesDir = Files.createDirectories(workDir.resolve("root-volumes"));
        Path runtimeDir = Files.createDirectories(workDir.resolve("runtime"));

        Path seed24 = Files.createFile(workDir.resolve("ubuntu-24.04.5-uml-arm64-rootfs.tar.gz"));
        byte[] bytes24 = "SYNTHETIC_2404_GZ".getBytes(StandardCharsets.UTF_8);
        Files.write(seed24, bytes24);
        String sha24 = sha256(bytes24);

        Path seed26 = Files.createFile(
                workDir.resolve("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz"));
        byte[] bytes26 = "SYNTHETIC_2604_XZ".getBytes(StandardCharsets.UTF_8);
        Files.write(seed26, bytes26);
        String sha26 = sha256(bytes26);

        AtomicReference<String> lastMarker = new AtomicReference<>();
        UmlProcessFactory fakeFactory = (spec, cols, rows) -> {
            Path stageDir = spec.ephemeralRootDir();
            try {
                lastMarker.set(Files.readString(
                        stageDir.resolve("guest-assets/etc/orchestella/provision-marker")));
                String script = Files.readString(stageDir.resolve("um-command.sh"));
                writeValidExt4Magic(spec.ubd0Path(), 4L * 1024L * 1024L * 1024L);
                return new FakeProvisionProcess(
                        0, extractSuccessTokenFromScript(script) + "\n", false, true);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        };
        UmlInstanceRootfsProvisioner provisioner = new UmlInstanceRootfsProvisioner(
                fakeFactory,
                new UmlRootReservationRegistry(),
                debianToolchainStager(),
                path -> 16L * 1024L * 1024L * 1024L,
                FIXED_CLOCK);

        String nobleSources =
                "deb [signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] http://ports.ubuntu.com/ubuntu-ports/ noble main\n";
        String resoluteDeb822 = ""
                + "Types: deb\n"
                + "URIs: http://archive.ubuntu.com/ubuntu/\n"
                + "Suites: resolute resolute-updates\n"
                + "Components: main universe\n"
                + "Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg\n";
        String resoluteNoSignedBy = ""
                + "Types: deb\n"
                + "URIs: http://archive.ubuntu.com/ubuntu/\n"
                + "Suites: resolute\n"
                + "Components: main\n";

        // Cross-version APT suite rewrite MUST fail closed in both directions.
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_APT_SUITE_MISMATCH,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-noble-apt",
                        "g1",
                        volumesDir.resolve("u26-noble-apt.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seed26, null, null, sha26, bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, null, null, false, "sources.list",
                                nobleSources.getBytes(StandardCharsets.UTF_8)),
                        true)));

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_APT_SUITE_MISMATCH,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u24-resolute-apt",
                        "g2",
                        volumesDir.resolve("u24-resolute-apt.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", seed24, null, null, sha24, bytes24.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, null, null, false, "ubuntu.sources",
                                resoluteDeb822.getBytes(StandardCharsets.UTF_8)),
                        true)));

        // Deb822 missing Signed-By MUST be rejected.
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_APT_SUITE_MISMATCH,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-unsigned",
                        "g3",
                        volumesDir.resolve("u26-unsigned.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seed26, null, null, sha26, bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, null, null, false, "ubuntu.sources",
                                resoluteNoSignedBy.getBytes(StandardCharsets.UTF_8)),
                        true)));

        // Cross-version seed archive passed under the wrong Ubuntu version MUST fail closed.
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_UNSUPPORTED_ARCHIVE_FORMAT,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-with-24-seed",
                        "g4",
                        volumesDir.resolve("u26-bad-seed.raw"),
                        4L * 1024L * 1024L * 1024L,
                        "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seed24, null, null, sha24, bytes24.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        null, true)));

        // Missing, .part, and digest-mismatched 26.04.1 seed rejection.
        Path missing26 = workDir.resolve("missing-ubuntu-26.04.tar.xz");
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_PARTIAL_INPUT,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-missing", "g5", volumesDir.resolve("u26-missing.raw"),
                        4L * 1024L * 1024L * 1024L, "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", missing26, null, null, sha26, bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, null, true)));

        Path part26 = Files.write(
                workDir.resolve("ubuntu-26.04-server-cloudimg-arm64-root.tar.xz.part"), bytes26);
        assertReason(
                UmlInstanceRootfsProvisioner.REASON_PARTIAL_INPUT,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-part", "g6", volumesDir.resolve("u26-part.raw"),
                        4L * 1024L * 1024L * 1024L, "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", part26, null, null, sha26, bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, null, true)));

        assertReason(
                UmlInstanceRootfsProvisioner.REASON_CHECKSUM_MISMATCH,
                () -> provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "u26-bad-sha", "g7", volumesDir.resolve("u26-bad-sha.raw"),
                        4L * 1024L * 1024L * 1024L, "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seed26, null, null, "0".repeat(64), bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64, null, true)));

        // Side-by-side coexistence: 24.04 and 26.04.1 write distinct markers and volumes.
        UmlInstanceRootfsProvisioner.ProvisionReceipt r24 =
                provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-coexist-24", "g8", volumesDir.resolve("coexist-24.raw"),
                        4L * 1024L * 1024L * 1024L, "qa-uml-ubuntu",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "24.04", seed24, null, null, sha24, bytes24.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, null, null, false, "sources.list",
                                nobleSources.getBytes(StandardCharsets.UTF_8)),
                        false));
        String marker24 = lastMarker.get();

        UmlInstanceRootfsProvisioner.ProvisionReceipt r26 =
                provisioner.provision(new UmlInstanceRootfsProvisioner.ProvisionRequest(
                        "inst-coexist-26", "g9", volumesDir.resolve("coexist-26.raw"),
                        4L * 1024L * 1024L * 1024L, "qa-uml-ubuntu26",
                        new UmlInstanceRootfsProvisioner.SeedInput(
                                "ubuntu", "26.04.1", seed26, null, null, sha26, bytes26.length),
                        UmlInstanceRootfsProvisioner.ProvisionMode.CREATE_NEW,
                        null, "/k", "/s", runtimeDir, new Object(), (i, g) -> true, null,
                        5_000L, 500L, 500L, 500L,
                        UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64,
                        new UmlInstanceRootfsProvisioner.GuestProvisionSpec(
                                null, null, null, false, "ubuntu.sources",
                                resoluteDeb822.getBytes(StandardCharsets.UTF_8)),
                        true));
        String marker26 = lastMarker.get();

        assertEquals("24.04", r24.distroVersion());
        assertEquals("26.04.1", r26.distroVersion());
        assertFalse(r24.volumeId().equals(r26.volumeId()));
        assertFalse(r24.rootfsSha256().equals(r26.rootfsSha256()));
        assertTrue(marker24.contains("distro_codename=noble\n"));
        assertTrue(marker24.contains("archive_format=TAR_GZ\n"));
        assertTrue(marker26.contains("distro_codename=resolute\n"));
        assertTrue(marker26.contains("archive_format=TAR_XZ\n"));
    }
}
