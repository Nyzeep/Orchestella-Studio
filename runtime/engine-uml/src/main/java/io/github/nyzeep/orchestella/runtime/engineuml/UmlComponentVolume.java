package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.contract.StorageContract;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader.Components;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlGuestComponentUpgrader.Inventory;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner.GenerationGuard;
import io.github.nyzeep.orchestella.runtime.engineuml.UmlInstanceRootfsProvisioner.ProvisionException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/** A component transaction never boots the installed OS or writes to the current root device. */
public final class UmlComponentVolume {
    private static final int BLOCK_BYTES = 64 * 1024;
    private static final long HEADROOM = 64L << 20;

    private UmlComponentVolume() {}

    public record Inspection(Inventory inventory, String volumeSha256) {}

    @FunctionalInterface
    interface Guest {
        Inventory run(Path volume, boolean writeCopy) throws IOException;
    }

    public static Inspection maintain(
            UmlInstanceRootfsProvisioner provisioner, UmlLaunchSpec boot, Components components,
            UmlRootReservationRegistry.Reservation reservation, GenerationGuard guard, Object stateMonitor,
            String approvedVolumeSha256, Path transactionDir) throws IOException {
        return execute(reservation.normalizedPath(), components.bundle().bundleSha256(), approvedVolumeSha256,
                transactionDir, new StorageContract.DefaultStorageSpaceChecker(), stateMonitor,
                () -> !reservation.isReleased() && guard.isCurrent(reservation.instanceId(), reservation.generation()),
                (disk, write) -> provisioner.runComponentGuest(
                        boot, disk, write, components, reservation, guard));
    }

    static Inspection execute(Path root, String target, String approved, Path transactionDir,
                              StorageContract.StorageSpaceChecker space, Object stateMonitor,
                              BooleanSupplier current, Guest guest) throws IOException {
        requireCurrent(current);
        byte[] uuid = checkColdDisk(root);
        if (approved == null) {
            Fingerprint before = fingerprint(root);
            Inventory inventory = guest.run(root, false);
            requireCurrent(current);
            if (!before.equals(fingerprint(root))) throw new IOException("volume changed during inspection");
            return new Inspection(inventory, before.sha256());
        }
        if (!approved.matches("[a-f0-9]{64}")) throw new IOException("missing component approval");
        BasicFileAttributes initial = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        SparseOutput budget = new SparseOutput(null);
        Fingerprint source = scan(root, budget);
        if (!approved.equals(source.sha256())) throw new IOException("approved volume changed");
        Path backup = transactionDir.resolve("disk.previous");
        boolean reuse = Files.exists(backup, LinkOption.NOFOLLOW_LINKS);
        if (reuse && (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)
                || Files.isSameFile(backup, root) || !source.equals(fingerprint(backup)))) {
            throw new IOException("invalid recovery point");
        }
        long required = Math.addExact(Math.multiplyExact(budget.bytes, reuse ? 1L : 2L), HEADROOM);
        StorageContract.StoragePreflight.checkCreationSpace(space, root.getParent(), required);
        Path copy = verifiedCopy(root, source, budget.bytes, transactionDir.resolve("candidate.part"));
        boolean retain = false;
        try {
            requireCurrent(current);
            Inventory verified = guest.run(copy, true);
            if (!verified.changedFiles().isEmpty() || !target.equals(verified.currentSha256())
                    || Files.size(copy) != source.size() || !Arrays.equals(uuid, checkColdDisk(copy))) {
                throw new IOException("component verification failed");
            }
            try (RandomAccessFile file = new RandomAccessFile(copy.toFile(), "rw")) {
                file.getFD().sync();
            }
            requireCurrent(current);
            if (!reuse) {
                // The rollback image must already be independent if the host dies between the
                // two renames. A hard link to the running path would follow future guest writes.
                Path recovery = verifiedCopy(root, source, budget.bytes, transactionDir.resolve("recovery.part"));
                try {
                    requireCurrent(current);
                    if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
                        throw new IOException("recovery point changed");
                    }
                    Files.move(recovery, backup, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(recovery);
                }
            }
            if (!source.equals(fingerprint(root)) || !source.equals(fingerprint(backup))) {
                throw new IOException("original or recovery point changed");
            }
            synchronized (stateMonitor) {
                requireCurrent(current);
                BasicFileAttributes latest = Files.readAttributes(
                        root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!latest.isRegularFile() || initial.size() != latest.size()
                        || !initial.lastModifiedTime().equals(latest.lastModifiedTime())
                        || !Objects.equals(initial.fileKey(), latest.fileKey())) {
                    throw new IOException("volume replaced before commit");
                }
                // Until the single atomic rename the canonical path still names the original.
                // No copy/delete fallback. Never automatically restore over a later user write.
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS) || Files.isSameFile(backup, root)) {
                    throw new IOException("missing independent recovery point");
                }
                Files.move(copy, root, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                retain = true;
            }
            return new Inspection(verified, source.sha256());
        } catch (ProvisionException failure) {
            retain = UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
            throw failure;
        } finally {
            if (!retain) Files.deleteIfExists(copy);
        }
    }

    private static Path verifiedCopy(Path root, Fingerprint source, long budget, Path copy) throws IOException {
        Files.createFile(copy);
        try {
            if (copy.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rw-------"));
            }
            SparseOutput output = new SparseOutput(copy);
            if (!source.equals(scan(root, output)) || output.bytes != budget || !source.equals(fingerprint(copy))) {
                throw new IOException("component copy mismatch");
            }
            return copy;
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(copy);
            throw failure;
        }
    }

    private static void requireCurrent(BooleanSupplier current) throws IOException {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) {
            throw new InterruptedIOException("component maintenance cancelled");
        }
    }

    private static byte[] checkColdDisk(Path disk) throws IOException {
        UmlVolumeInspector.requireValidExt4Superblock(disk);
        byte[] data = new byte[120];
        try (RandomAccessFile file = new RandomAccessFile(disk.toFile(), "r")) {
            file.seek(1024);
            file.readFully(data);
        }
        ByteBuffer sb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        // EXT4_VALID_FS only, no INCOMPAT_RECOVER. A read-only mount must never replay the journal.
        byte[] uuid = Arrays.copyOfRange(data, 104, 120);
        if (sb.getShort(58) != 1 || (sb.getInt(96) & 4) != 0 || Arrays.equals(uuid, new byte[16])) {
            throw new IOException("unclean or unidentified component disk");
        }
        return uuid;
    }

    private record Fingerprint(String sha256, long size) {}

    /** Only estimation and actual sparse writes need the exact non-hole byte count. */
    private static final class SparseOutput {
        final Path destination;
        long bytes;
        SparseOutput(Path destination) { this.destination = destination; }
    }

    private static Fingerprint fingerprint(Path disk) throws IOException {
        // Read the entire logical volume, including holes. Do not recalculate the
        // copy budget on independent readbacks where no block will be written.
        return scan(disk, null);
    }

    static boolean isFullZeroBlock(LongBuffer words, int count) {
        // Short reads are always copied. A full block contains only complete words.
        if (count != BLOCK_BYTES) return false;
        for (int i = 0; i < BLOCK_BYTES / Long.BYTES; i++) {
            if (words.get(i) != 0L) return false;
        }
        return true;
    }

    private static Fingerprint scan(Path source, SparseOutput sparse) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        long size = 0;
        Path copy = sparse == null ? null : sparse.destination;
        try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             RandomAccessFile output = copy == null ? null : new RandomAccessFile(copy.toFile(), "rw")) {
            byte[] buffer = new byte[BLOCK_BYTES];
            LongBuffer words = sparse == null ? null : ByteBuffer.wrap(buffer).order(ByteOrder.nativeOrder()).asLongBuffer();
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                hash.update(buffer, 0, count);
                if (sparse != null && !isFullZeroBlock(words, count)) {
                    if (output != null) {
                        output.seek(size);
                        output.write(buffer, 0, count);
                    }
                    sparse.bytes += count;
                }
                size += count;
            }
            if (output != null) {
                output.setLength(size);
                output.getFD().sync();
            }
        }
        return new Fingerprint(GuestFeatureBundleExtractor.toHex(hash.digest()), size);
    }
}
