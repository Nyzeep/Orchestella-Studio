package io.github.nyzeep.orchestella.runtime.instance;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.contract.VmHardwareConfig;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.Controller;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.DistroReference;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.FileStore;
import io.github.nyzeep.orchestella.runtime.instance.InstanceLifecycle.Instance;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Verifies {@link InstanceFileStore#list()} per-entry fault isolation and API 26-safe
 * persistence round-trips across metadata codec, diagnostics, snapshots, and directory exports.
 */
public final class InstanceFileStoreFaultIsolationTest {
    private static final Clock CLOCK =
            Clock.fixed(Instant.ofEpochMilli(1_789_000_000_000L), ZoneOffset.UTC);

    @Rule public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void listSkipsMalformedAndFutureSchemaMetadataWithoutTouchingBadFiles() throws Exception {
        Path dir = temporaryFolder.newFolder("fault-isolation").toPath();
        FileStore store = new FileStore(dir);
        Controller controller = new Controller(store, CLOCK);

        Instance healthyA = controller.create(
                new DistroReference("alpine", "3.24.1"), dir.resolve("healthy-a.raw"));
        Instance healthyB = controller.create(
                new DistroReference("debian", "13"), dir.resolve("healthy-b.raw"));

        String malformedId = "00000000-0000-4000-8000-0000000000aa";
        Path malformedFile = dir.resolve(malformedId + ".properties");
        Files.write(
                malformedFile,
                ("id=" + malformedId + "\nstate=CORRUPTED_STATE\n").getBytes(StandardCharsets.UTF_8));

        String brokenEscapeId = "00000000-0000-4000-8000-0000000000bb";
        Path brokenEscapeFile = dir.resolve(brokenEscapeId + ".properties");
        Files.write(
                brokenEscapeFile,
                ("id=\\uZZZZ\n").getBytes(StandardCharsets.UTF_8));

        String futureSchemaId = "00000000-0000-4000-8000-0000000000cc";
        Path futureSchemaFile = dir.resolve(futureSchemaId + ".properties");
        Properties futureProperties = healthyA.toProperties();
        futureProperties.setProperty("id", futureSchemaId);
        futureProperties.setProperty("metadata.schemaVersion", "999");
        try (OutputStream output = Files.newOutputStream(futureSchemaFile)) {
            futureProperties.store(output, "future schema fixture");
        }

        byte[] malformedBefore = Files.readAllBytes(malformedFile);
        byte[] brokenEscapeBefore = Files.readAllBytes(brokenEscapeFile);
        byte[] futureBefore = Files.readAllBytes(futureSchemaFile);

        List<Instance> listed = store.list();
        List<String> expectedIds = Arrays.asList(healthyA.id(), healthyB.id());
        Collections.sort(expectedIds);

        assertEquals("healthy siblings must still be listed", 2, listed.size());
        assertEquals(expectedIds.get(0), listed.get(0).id());
        assertEquals(expectedIds.get(1), listed.get(1).id());

        assertTrue("malformed metadata file remains on disk", Files.isRegularFile(malformedFile));
        assertTrue("broken-escape metadata file remains on disk", Files.isRegularFile(brokenEscapeFile));
        assertTrue("future-schema metadata file remains on disk", Files.isRegularFile(futureSchemaFile));
        assertArrayEquals("malformed file bytes untouched", malformedBefore, Files.readAllBytes(malformedFile));
        assertArrayEquals("broken-escape file bytes untouched", brokenEscapeBefore, Files.readAllBytes(brokenEscapeFile));
        assertArrayEquals("future-schema file bytes untouched", futureBefore, Files.readAllBytes(futureSchemaFile));

        assertLoadThrowsIoException(store, malformedId);
        assertLoadThrowsIoException(store, brokenEscapeId);
        assertLoadThrowsIoException(store, futureSchemaId);
        assertEquals(healthyA.id(), store.load(healthyA.id()).id());
        assertEquals(healthyB.id(), store.load(healthyB.id()).id());
    }

    @Test
    public void listPropagatesDirectoryLevelIoException() throws Exception {
        Path dir = temporaryFolder.newFolder("missing-dir").toPath();
        FileStore store = new FileStore(dir);
        Files.delete(dir);

        try {
            store.list();
            fail("directory-level IOException from Files.list must propagate");
        } catch (IOException expected) {
            // Expected when backing directory is missing.
        }
    }

    @Test
    public void metadataCodecRoundTripsRootVolumeCrashLogPathAndDiagnosticExport() throws Exception {
        Path dir = temporaryFolder.newFolder("codec-roundtrip").toPath();
        FileStore store = new FileStore(dir.resolve("store"));
        Controller controller = new Controller(store, CLOCK);

        Path rootVolume = dir.resolve("volumes").resolve("alpine-root.raw");
        Path crashLog = dir.resolve("logs").resolve("crash-stderr.log");
        Files.createDirectories(crashLog.getParent());
        Files.write(crashLog, "panic: kernel fault line 1\n".getBytes(StandardCharsets.UTF_8));

        Instance created = controller.create(new DistroReference("alpine", "3.24.1"), rootVolume);
        controller.beginProvisioning(created.id());
        controller.completeProvisioning(created.id());
        controller.start(created.id());
        controller.recordCrash(created.id(), 139, crashLog, "guest terminated abnormally");

        Instance original = store.load(created.id());
        Properties encoded = InstanceMetadataCodec.encode(original);
        Instance decoded = InstanceMetadataCodec.decode(encoded);

        assertEquals(rootVolume.normalize(), decoded.rootVolume());
        assertNotNull(decoded.crashDiagnostic());
        assertEquals(crashLog.toAbsolutePath().normalize(), decoded.crashDiagnostic().logPath());
        assertEquals(139, decoded.crashDiagnostic().exitCode());
        assertEquals("guest terminated abnormally", decoded.crashDiagnostic().message());

        Path exportedReport = dir.resolve("exports").resolve("diagnostic.txt");
        controller.exportDiagnostic(created.id(), exportedReport);
        String reportText = new String(Files.readAllBytes(exportedReport), StandardCharsets.UTF_8);
        assertTrue(reportText.contains("Instance ID:       " + created.id()));
        assertTrue(reportText.contains("panic: kernel fault line 1"));
    }

    @Test
    public void snapshotManagerRoundTripsSaveLoadAndRevert() throws Exception {
        Path dir = temporaryFolder.newFolder("snapshot-roundtrip").toPath();
        FileStore store = new FileStore(dir.resolve("store"));
        Controller controller = new Controller(store, CLOCK);

        Path disk = dir.resolve("instance.raw");
        Files.write(disk, "SNAPSHOT_BASELINE_BYTES".getBytes(StandardCharsets.UTF_8));

        VmHardwareConfig hw = new VmHardwareConfig(4, 4096, 8L * 1024 * 1024 * 1024, true, "quiet");
        Instance instance = controller.create(new DistroReference("ubuntu", "24.04"), disk, hw);
        controller.beginProvisioning(instance.id());
        controller.completeProvisioning(instance.id());

        Path snapshotsDir = dir.resolve("snapshots");
        InstanceSnapshotManager writer = new InstanceSnapshotManager(snapshotsDir, store, CLOCK);
        InstanceSnapshotNode created = writer.createSnapshot(instance.id(), "Baseline", "Clean install");

        InstanceSnapshotManager reader = new InstanceSnapshotManager(snapshotsDir, store, CLOCK);
        List<InstanceSnapshotNode> loaded = reader.listSnapshots(instance.id());
        assertEquals(1, loaded.size());
        assertEquals(created, loaded.get(0));

        Files.write(disk, "MUTATED_DISK_BYTES".getBytes(StandardCharsets.UTF_8));
        assertTrue(reader.revertToSnapshot(instance.id(), created.snapshotId()));
        assertEquals(
                "SNAPSHOT_BASELINE_BYTES",
                new String(Files.readAllBytes(disk), StandardCharsets.UTF_8));
    }

    @Test
    public void storageManagerExportToDirectoryAndVerifyRoundTrip() throws Exception {
        Path dir = temporaryFolder.newFolder("storage-export").toPath();
        FileStore store = new FileStore(dir.resolve("store"));
        Controller controller = new Controller(store, CLOCK);

        Path rootVolume = dir.resolve("debian.raw");
        Files.write(rootVolume, "ROOT_VOLUME_EXPORT_SENTINEL".getBytes(StandardCharsets.UTF_8));

        Instance instance = controller.create(new DistroReference("debian", "13"), rootVolume);
        controller.beginProvisioning(instance.id());
        controller.completeProvisioning(instance.id());

        Path exportDir = dir.resolve("exported-bundle");
        StorageContract.InstanceExportMetadata exported =
                controller.exportToDirectory(instance.id(), exportDir, path -> 64L * 1024L * 1024L);
        StorageContract.InstanceExportMetadata verified =
                InstanceStorageManager.verifyDirectoryExport(exportDir);

        assertEquals(exported, verified);
        assertEquals(instance.id(), verified.instanceId());
        assertEquals("debian", verified.distroId());
        assertEquals("13", verified.distroVersion());
    }

    private static void assertLoadThrowsIoException(FileStore store, String id) {
        try {
            store.load(id);
            fail("FileStore.load must fail closed with IOException for " + id);
        } catch (IOException expected) {
            // Expected fail-closed behavior.
        }
    }
}
