package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader.Components;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader.Inventory;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UmlComponentVolumeTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private static final String TAG = "ORC_COMPONENT_1234 ";
    private static final String TARGET = "a".repeat(64);
    private static final Inventory VERIFIED = new Inventory(TARGET, List.of());
    private final AtomicBoolean active = new AtomicBoolean(true);
    private Path root;
    private String approved;
    private byte[] original;

    @Before public void prepare() throws Exception {
        root = folder.newFile("volume.raw").toPath();
        original = new byte[256 * 1024];
        original[1080] = 0x53;
        original[1081] = (byte) 0xef;
        original[1082] = 1;
        original[1128] = 3;
        original[8192] = 42;
        Files.write(root, original);
        approved = execute(null, (path, write) -> {
            assertFalse(write);
            assertEquals(root, path);
            return new Inventory("", List.of("profilectl"));
        }).volumeSha256();
    }

    private UmlComponentVolume.Inspection execute(String approval, UmlComponentVolume.Guest helper)
            throws IOException {
        return UmlComponentVolume.execute(root, TARGET, approval, root.getParent(), ignored -> Long.MAX_VALUE,
                this, active::get, helper);
    }

    private void writeByte(Path copy, int offset) throws IOException {
        assertFalse(Files.isSameFile(root, copy));
        try (RandomAccessFile disk = new RandomAccessFile(copy.toFile(), "rw")) {
            disk.seek(offset);
            disk.write(77);
        }
    }

    @Test public void zeroCheckMatchesByteComparisonAtEveryOffsetIncludingTheLastByte() {
        byte[] zeros = new byte[64 * 1024];
        byte[] buffer = new byte[zeros.length];
        var words = ByteBuffer.wrap(buffer).order(ByteOrder.nativeOrder()).asLongBuffer();
        assertTrue(UmlComponentVolume.isFullZeroBlock(words, buffer.length));
        for (int offset = 0; offset < buffer.length; offset++) {
            buffer[offset] = (byte) (1 << (offset % 8));
            assertEquals(Arrays.equals(buffer, zeros), UmlComponentVolume.isFullZeroBlock(words, buffer.length));
            buffer[offset] = 0;
        }
        assertTrue(UmlComponentVolume.isFullZeroBlock(words, buffer.length));
    }

    @Test public void shortReadsAreNeverHolesEvenWithZeroOrStaleBufferTails() {
        byte[] buffer = new byte[64 * 1024];
        var words = ByteBuffer.wrap(buffer).order(ByteOrder.nativeOrder()).asLongBuffer();
        for (int count = 0; count < buffer.length; count++) {
            assertFalse(UmlComponentVolume.isFullZeroBlock(words, count));
            buffer[count] = -1;
            assertFalse(UmlComponentVolume.isFullZeroBlock(words, count));
            buffer[count] = 0;
        }
    }

    @Test public void sparseCopiesAndSpaceBudgetIncludeBothBoundaryBytesAndTheShortTail() throws Exception {
        int block = 64 * 1024;
        byte[] data = Arrays.copyOf(original, 4 * block + 37);
        data[2 * block - 1] = 1;
        data[2 * block] = -1;
        Files.write(root, data);
        String digest = execute(null, (path, write) -> VERIFIED).volumeSha256();
        // Three written blocks, one hole and a short all-zero tail, for each independent copy.
        long needed = 2L * (3 * block + 37) + (64L << 20);
        var shortage = assertThrows(StorageContract.InsufficientStorageException.class, () ->
                UmlComponentVolume.execute(root, TARGET, digest, root.getParent(), p -> needed - 1,
                        this, active::get, (path, write) -> { throw new AssertionError("unexpected guest"); }));
        assertEquals(needed, shortage.requiredBytes());
        UmlComponentVolume.execute(root, TARGET, digest, root.getParent(), p -> needed,
                this, active::get, (path, write) -> {
                    assertTrue(write);
                    assertArrayEquals(data, Files.readAllBytes(path));
                    return VERIFIED;
                });
        assertArrayEquals(data, Files.readAllBytes(root));
        assertArrayEquals(data, Files.readAllBytes(root.resolveSibling("disk.previous")));
    }

    @Test public void commitsOnlyTheVerifiedCopyAndKeepsIndependentOriginal() throws Exception {
        var result = execute(approved, (copy, write) -> {
            assertTrue(write);
            assertArrayEquals(original, Files.readAllBytes(copy));
            writeByte(copy, 4096);
            assertArrayEquals(original, Files.readAllBytes(root));
            return VERIFIED;
        });
        assertEquals(VERIFIED, result.inventory());
        Path backup = root.resolveSibling("disk.previous");
        assertFalse(Files.isSameFile(root, backup));
        assertArrayEquals(original, Files.readAllBytes(backup));
        assertEquals(77, Files.readAllBytes(root)[4096]);
        assertEquals(42, Files.readAllBytes(root)[8192]);
        assertThrows(IOException.class, () -> execute(approved, (p, w) -> VERIFIED));
        assertEquals(77, Files.readAllBytes(root)[4096]);
    }

    @Test public void readbacksIncludeEveryByteEvenWhenTheSparseBudgetIsUnchanged() throws Exception {
        // Same length and same number of nonzero blocks, with a change at the very end.
        original[original.length - 1] = 1;
        Files.write(root, original);
        byte[] changed = original.clone();
        changed[changed.length - 1] = 2;
        assertThrows(IOException.class, () -> execute(null, (path, write) -> {
            assertFalse(write);
            Files.write(path, changed);
            return VERIFIED;
        }));

        Files.write(root, original);
        String digest = execute(null, (path, write) -> VERIFIED).volumeSha256();
        assertEquals(GuestFeatureBundleExtractor.toHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(original)), digest);
        Path backup = root.resolveSibling("disk.previous");
        Files.write(backup, original);
        IOException failure = assertThrows(IOException.class, () -> execute(digest, (path, write) -> {
            assertTrue(write);
            Files.write(backup, changed);
            return VERIFIED;
        }));
        assertEquals("original or recovery point changed", failure.getMessage());
        assertArrayEquals(original, Files.readAllBytes(root));
        assertFalse(Files.exists(root.resolveSibling("candidate.part")));
    }

    @Test public void interruptedReadbackCannotReturnAnInspection() {
        AtomicBoolean inspected = new AtomicBoolean();
        try {
            IOException failure = assertThrows(IOException.class, () -> UmlComponentVolume.execute(
                    root, TARGET, null, root.getParent(), ignored -> Long.MAX_VALUE, this,
                    () -> {
                        // Interrupt after the ownership guard's initial interrupt check, just before readback.
                        if (inspected.get()) Thread.currentThread().interrupt();
                        return true;
                    }, (path, write) -> {
                        inspected.set(true);
                        return VERIFIED;
                    }));
            assertTrue(inspected.get());
            assertTrue(failure instanceof java.io.InterruptedIOException
                    || failure instanceof java.nio.channels.ClosedByInterruptException);
        } finally {
            Thread.interrupted();
        }
    }

    @Test public void abortsBeforePublicationOnFailureStaleOwnerOrInvalidEvidence() throws Exception {
        for (String cause : List.of("interruption", "owner", "content", "uuid", "dirty", "version")) {
            active.set(true);
            assertThrows(IOException.class, () -> execute(approved, (copy, write) -> {
                writeByte(copy, 4096);
                switch (cause) {
                    case "interruption" -> throw new IOException("lost power");
                    case "owner" -> active.set(false);
                    case "content" -> { return new Inventory(TARGET, List.of("profilectl.py")); }
                    case "uuid" -> writeByte(copy, 1128);
                    case "dirty" -> writeByte(copy, 1120);
                    case "version" -> { return new Inventory("b".repeat(64), List.of()); }
                }
                return VERIFIED;
            }));
            assertArrayEquals(original, Files.readAllBytes(root));
            try (var paths = Files.list(root.getParent())) {
                assertEquals(List.of(root), paths.toList());
            }
        }
    }

    @Test public void rejectsUnconfirmedStaleAndOutOfSpaceWithoutInvokingWriter() throws Exception {
        UmlComponentVolume.Guest forbidden = (p, w) -> { throw new AssertionError("unexpected guest"); };
        assertThrows(StorageContract.InsufficientStorageException.class, () ->
                UmlComponentVolume.execute(root, TARGET, approved, root.getParent(), p -> 0, this, active::get, forbidden));
        assertThrows(IOException.class, () -> execute("", forbidden));
        assertThrows(IOException.class, () -> execute("f".repeat(64), forbidden));
        assertArrayEquals(original, Files.readAllBytes(root));
        original[1120] = 4;
        Files.write(root, original);
        assertThrows(IOException.class, () -> execute(null, forbidden));
    }

    @Test public void interruptionBetweenRenamesCannotTurnRecoveryIntoALiveAlias() throws Exception {
        Path backup = root.resolveSibling("disk.previous");
        assertThrows(IOException.class, () -> UmlComponentVolume.execute(root, TARGET, approved, root.getParent(),
                ignored -> Long.MAX_VALUE, this, () -> !Files.exists(backup), (copy, write) -> {
                    writeByte(copy, 4096);
                    return VERIFIED;
                }));
        assertFalse(Files.isSameFile(root, backup));
        assertArrayEquals(original, Files.readAllBytes(root));
        try (RandomAccessFile live = new RandomAccessFile(root.toFile(), "rw")) {
            live.seek(8192);
            live.write(55);
        }
        execute(null, (p, w) -> VERIFIED);
        assertFalse(Files.exists(root.resolveSibling("candidate.part")));
        assertFalse(Files.exists(root.resolveSibling("recovery.part")));
        assertArrayEquals(original, Files.readAllBytes(backup));
        assertEquals(55, Files.readAllBytes(root)[8192]);
        assertThrows(IOException.class, () -> execute(approved, (p, w) -> VERIFIED));
    }

    @Test public void refusesAnExistingCorruptRecoveryPointBeforeWriting() throws Exception {
        Path backup = root.resolveSibling("disk.previous");
        Files.write(backup, new byte[]{3});
        assertThrows(IOException.class, () -> execute(approved, (p, w) -> {
            throw new AssertionError("corrupt recovery point");
        }));
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(backup));
        assertArrayEquals(original, Files.readAllBytes(root));
    }

    @Test public void checksEachFileAndModeEvenWhenTheMarkerSaysCurrent() throws Exception {
        var bundle = GuestInitTestFixture.loadFeatureBundle();
        var components = new Components("instance", TARGET, UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64), bundle);
        Path stage = folder.newFolder("inspect").toPath();
        components.stage(stage, false);
        assertFalse(Files.exists(stage.resolve("profilectl.py")));
        var entries = Files.readAllLines(stage.resolve("manifest"));
        String console = TAG + String.join("\r\n" + TAG, entries) + "\r\n" + TAG + "DONE\r\n";
        assertEquals(new Inventory(bundle.bundleSha256(), List.of()), components.read(console, TAG));
        String wrongMode = console.replace("profilectl.py:0755:", "profilectl.py:0644:");
        assertEquals(List.of("profilectl.py"), components.read(wrongMode, TAG).changedFiles());
        var missing = components.read(console.replaceFirst("profilectl:0755:[a-f0-9]+", "profilectl:missing"), TAG);
        assertEquals(List.of("profilectl"), missing.changedFiles());
        assertEquals("", missing.currentSha256());
        assertThrows(IOException.class, () -> components.read(console + TAG + "DONE", TAG));
        assertThrows(IOException.class, () -> components.read(console.replace("DONE", "FAIL"), TAG));
        assertThrows(IOException.class, () -> components.read(console.replace(TAG, "wrong boot"), TAG));
        assertThrows(IllegalArgumentException.class, () -> new Components("instance", TARGET,
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                        "void", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64), bundle));
    }

    @Test public void explicitMaintenanceRecognizesOnlyTheManagedDebianForwarder() throws Exception {
        var bundle = GuestInitTestFixture.loadFeatureBundle();
        var components = new Components("instance", TARGET, UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64), bundle);
        Path stage = folder.newFolder("relay").toPath();
        components.stage(stage, true);
        String file = "forward-connection.sh";
        String script = Files.readString(stage.resolve(file));
        assertEquals(UmlPersistentGuestScripts.debianForwardConnectionScript(), script);
        String current = file + ":0755:" + GuestFeatureBundleExtractor.sha256Hex(Files.readAllBytes(stage.resolve(file)));
        var manifest = Files.readAllLines(stage.resolve("manifest"));
        assertTrue(manifest.contains(current));
        String console = TAG + String.join("\n" + TAG, manifest) + "\n" + TAG + "DONE\n";
        String legacy = file + ":0755:15eed58e5a3e183da2301fa8123bb13adce146d96229acf4884b28071f2ba9ef";
        assertEquals(List.of(file), components.read(console.replace(current, legacy), TAG).changedFiles());
        assertEquals(List.of(), components.read(console, TAG).changedFiles());
        for (String bad : List.of(file + ":missing", file + ":0755:" + "0".repeat(64),
                                  legacy.replace("0755", "0777"))) {
            assertThrows(IOException.class, () -> components.read(console.replace(current, bad), TAG));
        }
    }

    @Test public void interruptedSpawnKeepsTheStageAndOriginalLeaseUntilReaped() throws Exception {
        var registry = new UmlRootReservationRegistry();
        var lease = registry.acquire(root, "instance", "gen");
        var profile = UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "debian", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        var components = new Components("instance", TARGET, profile, GuestInitTestFixture.loadFeatureBundle());
        var spec = UmlLaunchSpec.builder().kernelPath("/kernel").stubExePath("/stub")
                .rootMode(UmlLaunchSpec.RootMode.EXT4_UBD).ubd0Path(root).runtimeDir(root.getParent()).build();
        var provisioner = new UmlInstanceRootfsProvisioner((helper, c, r) -> {
            assertTrue(helper.argv().contains("ubd0rd=" + root));
            assertFalse(helper.argv().contains("ubd0=" + root));
            throw new IOException("interrupted spawn", new InterruptedException());
        }, registry, stage -> {}, path -> Long.MAX_VALUE, Clock.systemUTC());
        var failure = assertThrows(UmlInstanceRootfsProvisioner.ProvisionException.class, () ->
                provisioner.runComponentGuest(spec, root, false, components, lease, (id, gen) -> true));
        assertEquals(UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED, failure.reason());
        assertTrue(registry.isReserved(root));
        try (var entries = Files.list(root.getParent())) {
            assertTrue(entries.anyMatch(path -> Files.isRegularFile(path.resolve("um-command.sh"))));
        }
    }
}
