package io.github.nyzeep.orchestella.runtime.instance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.UUID;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UmlComponentStorageTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final String id = UUID.randomUUID().toString();
    private final String digest = "b".repeat(64);
    private InstanceLifecycle.FileStore store;
    private Path root;
    private Path recovery;

    @Before public void start() throws Exception {
        store = new InstanceLifecycle.FileStore(folder.newFolder("instances").toPath());
        root = folder.newFolder("root-volumes").toPath().resolve("system.raw");
        prepare(id, root);
        try (var lease = store.reserveComponentStorage(id, digest)) {
            recovery = lease.transactionDir();
            Files.copy(root, recovery.resolve("disk.previous"));
        }
    }

    private void prepare(String key, Path disk) throws Exception {
        Files.writeString(disk, "unmodified");
        store.save(InstanceLifecycle.Instance.restore(key, new InstanceLifecycle.DistroReference("debian", "13"),
                disk, null, InstanceLifecycle.State.STOPPED, null, "lab", "labdev", false,
                new InstanceLifecycle.ProvisioningEvidence(1, "a".repeat(64), 55), Clock.systemUTC()));
    }

    @Test public void purgesOnlyOwnedDataAndRefusesDeleteDuringMaintenance() throws Exception {
        String other = UUID.randomUUID().toString();
        Path second = root.resolveSibling("other.raw");
        prepare(other, second);
        Path foreign;
        try (var lease = store.reserveComponentStorage(other, digest)) {
            foreign = Files.copy(second, lease.transactionDir().resolve("disk.previous"));
        }
        Path fake = Files.createFile(root.resolveSibling("system.raw.components-" + digest + ".previous"));
        Files.createFile(recovery.resolve("candidate.part"));
        try (var lease = store.reserveComponentStorage(id, null)) {
            assertNull(lease.transactionDir());
            assertFalse(Files.exists(recovery.resolve("candidate.part")));
            assertThrows(IllegalStateException.class, () -> store.delete(id));
        }
        store.delete(id);
        assertFalse(Files.exists(root));
        assertFalse(Files.exists(recovery));
        assertTrue(Files.exists(fake));
        assertEquals("unmodified", Files.readString(foreign));
        assertEquals("unmodified", Files.readString(second));
    }

    @Test public void unknownFilesBadReceiptAndCleanupFailureKeepMainDiskAndRecord() throws Exception {
        Path fake = Files.createFile(recovery.resolve("disk.previous.extra"));
        assertThrows(IOException.class, () -> store.delete(id));
        assertTrue(Files.exists(fake));
        Files.delete(fake);
        Path obstruction = Files.createDirectory(recovery.resolve("recovery.part"));
        assertThrows(IOException.class, () -> store.delete(id));
        Files.delete(obstruction);
        Files.writeString(recovery.resolve("owner"), "other instance");
        assertThrows(IOException.class, () -> store.delete(id));
        assertEquals("unmodified", Files.readString(recovery.resolve("disk.previous")));
        assertEquals(root, store.load(id).rootVolume());
        assertEquals("unmodified", Files.readString(root));
    }

    @Test public void noImplicitPurgeOfLinkedData() throws Exception {
        Path victim = Files.writeString(root.resolveSibling("other.raw"), "keep me");
        try {
            Files.createSymbolicLink(recovery.resolve("candidate.part"), victim);
        } catch (UnsupportedOperationException | IOException unavailable) {
            org.junit.Assume.assumeNoException(unavailable);
        }
        assertThrows(IOException.class, () -> store.delete(id));
        assertThrows(IOException.class, () -> store.reserveComponentStorage(id, null));
        assertEquals("keep me", Files.readString(victim));
        assertTrue(Files.isSymbolicLink(recovery.resolve("candidate.part")));
        assertTrue(Files.exists(root));
    }

    @Test public void interruptedClaimAndEmptyPurgeTailCanBeReentered() throws Exception {
        Path claim = recovery.resolve("owner");
        String prefix = Files.readString(claim).substring(0, 5);
        Files.delete(recovery.resolve("disk.previous"));
        Files.delete(claim);
        Files.writeString(recovery.resolve("owner.part"), prefix);
        try (var lease = store.reserveComponentStorage(id, digest)) {
            assertTrue(Files.isRegularFile(lease.transactionDir().resolve("owner")));
        }
        Files.delete(claim);
        store.delete(id);
        assertFalse(Files.exists(recovery));
    }
}
