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
    private static final byte[] ZERO = new byte[64 * 1024];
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
            String approvedVolumeSha256) throws IOException {
        return execute(reservation.normalizedPath(), components.bundle().bundleSha256(), approvedVolumeSha256,
                new StorageContract.DefaultStorageSpaceChecker(), stateMonitor,
                () -> !reservation.isReleased() && guard.isCurrent(reservation.instanceId(), reservation.generation()),
                (disk, write) -> provisioner.runComponentGuest(
                        boot, disk, write, components, reservation, guard));
    }

    static Inspection execute(Path root, String target, String approved,
                              StorageContract.StorageSpaceChecker space, Object stateMonitor,
                              BooleanSupplier current, Guest guest) throws IOException {
        requireCurrent(current);
        byte[] uuid = checkColdDisk(root);
        if (approved == null) {
            Fingerprint before = scan(root, null);
            Inventory inventory = guest.run(root, false);
            requireCurrent(current);
            if (!before.equals(scan(root, null))) throw new IOException("volume changed during inspection");
            return new Inspection(inventory, before.sha256());
        }
        if (!approved.matches("[a-f0-9]{64}")) throw new IOException("missing component approval");
        BasicFileAttributes initial = Files.readAttributes(root, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        Fingerprint source = scan(root, null);
        if (!approved.equals(source.sha256())) throw new IOException("approved volume changed");
        StorageContract.StoragePreflight.checkCreationSpace(
                space, root.getParent(), Math.addExact(source.copyBytes(), HEADROOM));
        Path copy = Files.createTempFile(root.getParent(), ".components-", ".part");
        boolean retain = false;
        try {
            if (copy.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rw-------"));
            }
            if (!source.equals(scan(root, copy)) || !source.equals(scan(copy, null))) {
                throw new IOException("component copy mismatch");
            }
            requireCurrent(current);
            Inventory verified = guest.run(copy, true);
            if (!verified.changedFiles().isEmpty() || !target.equals(verified.currentSha256())
                    || Files.size(copy) != source.size() || !Arrays.equals(uuid, checkColdDisk(copy))) {
                throw new IOException("component verification failed");
            }
            try (RandomAccessFile file = new RandomAccessFile(copy.toFile(), "rw")) {
                file.getFD().sync();
            }
            if (!source.equals(scan(root, null))) throw new IOException("original volume changed");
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
                Path backup = root.resolveSibling(root.getFileName() + ".components-" + approved + ".previous");
                boolean create = !Files.exists(backup, LinkOption.NOFOLLOW_LINKS);
                if (create) {
                    Files.createLink(backup, root);
                } else if (Files.isSymbolicLink(backup) || !Files.isSameFile(backup, root)) {
                    throw new IOException("recovery point already exists");
                }
                try {
                    requireCurrent(current);
                    Files.move(copy, root, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    retain = true;
                } catch (IOException | RuntimeException failure) {
                    if (create && Files.isSameFile(backup, root)) Files.delete(backup);
                    throw failure;
                }
            }
            return new Inspection(verified, source.sha256());
        } catch (ProvisionException failure) {
            retain = UmlInstanceRootfsProvisioner.REASON_GUEST_STOP_UNCONFIRMED.equals(failure.reason());
            throw failure;
        } finally {
            if (!retain) Files.deleteIfExists(copy);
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

    private record Fingerprint(String sha256, long size, long copyBytes) {}

    private static Fingerprint scan(Path source, Path copy) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        long size = 0;
        long bytes = 0;
        try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
             RandomAccessFile output = copy == null ? null : new RandomAccessFile(copy.toFile(), "rw")) {
            byte[] buffer = new byte[ZERO.length];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                hash.update(buffer, 0, count);
                if (count != ZERO.length || !Arrays.equals(buffer, ZERO)) {
                    if (output != null) {
                        output.seek(size);
                        output.write(buffer, 0, count);
                    }
                    bytes += count;
                }
                size += count;
            }
            if (output != null) {
                output.setLength(size);
                output.getFD().sync();
            }
        }
        return new Fingerprint(GuestFeatureBundleExtractor.toHex(hash.digest()), size, bytes);
    }
}
