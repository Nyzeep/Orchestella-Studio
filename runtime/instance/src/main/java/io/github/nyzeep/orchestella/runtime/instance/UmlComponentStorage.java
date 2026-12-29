package io.github.nyzeep.orchestella.runtime.instance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Instance-private, source-bound recovery points. No filename-based sweep of the volume directory. */
public final class UmlComponentStorage implements AutoCloseable {
    private static final ConcurrentHashMap<Path, UmlComponentStorage> ACTIVE = new ConcurrentHashMap<>();
    private static final List<String> FILES = List.of("candidate.part", "recovery.part", "disk.previous", "owner");
    private final Path instanceDir;
    private final Path transactionDir;

    private UmlComponentStorage(Path instanceDir, Path transactionDir) {
        this.instanceDir = instanceDir;
        this.transactionDir = transactionDir;
    }

    public Path transactionDir() {
        return transactionDir;
    }

    @Override public void close() {
        ACTIVE.remove(instanceDir, this);
    }

    private static Path directory(Path metadata, String id) throws IOException {
        InstanceLifecycle.requireInstanceId(id);
        return metadata.toRealPath().getParent().resolve("uml-component-recovery").resolve(id);
    }

    static UmlComponentStorage acquire(Path metadata, InstanceLifecycle.Instance instance, String approved)
            throws IOException {
        Path directory = directory(metadata, instance.id());
        if (approved != null && !approved.matches("[a-f0-9]{64}")) throw new IOException("invalid digest");
        Path transaction = approved == null ? null : directory.resolve(approved);
        var lease = new UmlComponentStorage(directory, transaction);
        if (ACTIVE.putIfAbsent(directory, lease) != null) throw new IOException("maintenance in progress");
        try {
            List<Path> points = validate(directory, instance);
            for (Path point : points) {
                Files.deleteIfExists(point.resolve("candidate.part"));
                Files.deleteIfExists(point.resolve("recovery.part"));
            }
            if (transaction != null && !points.contains(transaction)) {
                byte[] record = owner(instance, transaction);
                Files.createDirectories(directory);
                Files.createDirectory(transaction);
                Path stage = transaction.resolve("owner.part");
                Files.write(stage, record, StandardOpenOption.CREATE_NEW, StandardOpenOption.SYNC);
                Files.move(stage, transaction.resolve("owner"), StandardCopyOption.ATOMIC_MOVE);
            }
            return lease;
        } catch (IOException | RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    /** Validate every point before deleting any. Propagate failures while the main disk still exists. */
    static void purge(Path metadata, InstanceLifecycle.Instance instance) throws IOException {
        Path directory = directory(metadata, instance.id());
        if (ACTIVE.containsKey(directory)) throw new IllegalStateException("maintenance in progress");
        for (Path point : validate(directory, instance)) {
            for (String file : FILES) Files.deleteIfExists(point.resolve(file));
            Files.delete(point);
        }
        Files.deleteIfExists(directory);
    }

    private static List<Path> validate(Path directory, InstanceLifecycle.Instance instance) throws IOException {
        List<Path> points = new ArrayList<>();
        Path base = directory.getParent();
        if (Files.notExists(base, LinkOption.NOFOLLOW_LINKS)) return points;
        requireDirectory(base);
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return points;
        requireDirectory(directory);
        List<Path> unfinished = new ArrayList<>();
        try (var children = Files.newDirectoryStream(directory)) {
            for (Path point : children) {
                requireDirectory(point);
                if (!point.getFileName().toString().matches("[a-f0-9]{64}")) {
                    throw new IOException("unrecognized recovery point");
                }
                byte[] expected = owner(instance, point);
                Path claim = point.resolve("owner");
                Path stage = point.resolve("owner.part");
                int count = 0;
                try (var entries = Files.newDirectoryStream(point)) {
                    for (Path file : entries) {
                        count++;
                        if ((!file.equals(stage) && !FILES.contains(file.getFileName().toString()))
                                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                                || !sameOwner(file, point)
                                || Files.isSameFile(file, instance.rootVolume())) {
                            throw new IOException("unverified recovery file");
                        }
                    }
                }
                // Crash during initial receipt write, or immediately after purge removed the
                // receipt. An empty directory or an exact prefix without data is safe to retry.
                if (count == 0 || (count == 1 && Files.isRegularFile(stage, LinkOption.NOFOLLOW_LINKS)
                        && Files.size(stage) <= expected.length && Arrays.equals(
                        Arrays.copyOf(expected, (int) Files.size(stage)), Files.readAllBytes(stage)))) {
                    unfinished.add(point);
                    continue;
                }
                if (!Files.isRegularFile(claim, LinkOption.NOFOLLOW_LINKS)
                        || Files.exists(stage, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(claim) != expected.length || !Arrays.equals(expected, Files.readAllBytes(claim))) {
                    throw new IOException("recovery point ownership mismatch");
                }
                points.add(point);
            }
        }
        for (Path point : unfinished) {
            Files.deleteIfExists(point.resolve("owner.part"));
            Files.delete(point);
        }
        return points;
    }

    private static boolean sameOwner(Path file, Path directory) throws IOException {
        return Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).equals(
                Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS));
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !sameOwner(path, path.getParent())) {
            throw new IOException("unsafe recovery directory");
        }
    }

    private static byte[] owner(InstanceLifecycle.Instance instance, Path point) throws IOException {
        Path raw = instance.rootVolume();
        if (Files.isSymbolicLink(raw) || Files.isSymbolicLink(raw.getParent())) {
            throw new IOException("linked recovery source");
        }
        Path root = raw.toRealPath();
        Path files = point.getParent().getParent().getParent();
        if (!instance.isProvisioned() || instance.provisioningEvidence().rootfsSha256() == null
                || !(files.resolve("root-volumes").equals(root.getParent())
                        || files.resolve("qa-uml-roots").equals(root.getParent()))
                || !root.getFileName().toString().matches("[a-zA-Z0-9._-]+\\.raw")
                || Files.isSymbolicLink(root.getParent()) || !Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS)
                || !sameOwner(root, files)) {
            throw new IOException("unverified recovery source");
        }
        String body = "v1\n" + instance.id() + "\n" + instance.createdAtMillis() + "\n"
                + files.relativize(root) + "\n" + instance.provisioningEvidence().rootfsSha256()
                + "\n" + point.getFileName() + "\n";
        return body.getBytes(StandardCharsets.UTF_8);
    }
}
