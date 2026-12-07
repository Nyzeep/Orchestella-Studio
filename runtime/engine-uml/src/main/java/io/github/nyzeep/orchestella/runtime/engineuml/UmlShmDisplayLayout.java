package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Single-source naming and private directory layout contract for one per-instance, per-generation
 * UML SHM display ring under {@code <runtimeDir>/display-<safeInstance>-<safeGen>/}.
 *
 * <p>Enforces owner-only POSIX permissions ({@code 0700} directories, {@code 0600} {@code
 * display.shm}) whenever the host filesystem supports POSIX attributes, validates identifiers and
 * ring sizes fail-closed, and allocates a sparse {@code display.shm} inside {@code hostfs/} for
 * isolated {@code um.disphfs} mounting.
 */
public final class UmlShmDisplayLayout {
    public static final String DISPLAY_ENDPOINT_DIR_PREFIX = "display-";
    public static final String HOSTFS_SUBDIR_NAME = "hostfs";
    public static final String SHM_FILE_NAME = "display.shm";
    public static final long MIN_RING_FILE_SIZE_BYTES = 4096L;
    public static final long MAX_RING_FILE_SIZE_BYTES = 256L * 1024L * 1024L;

    private static final Set<PosixFilePermission> DIR_MODE_0700 =
            EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE);

    private static final Set<PosixFilePermission> FILE_MODE_0600 =
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    /** Immutable resolved paths for one {@code (instanceId, launchGeneration)} SHM display layout. */
    public record LayoutPaths(
            String instanceId,
            String launchGeneration,
            String safeGeneration,
            Path endpointDir,
            Path hostfsDir,
            Path shmFile) {
        public LayoutPaths {
            Objects.requireNonNull(instanceId, "instanceId");
            Objects.requireNonNull(launchGeneration, "launchGeneration");
            Objects.requireNonNull(safeGeneration, "safeGeneration");
            Objects.requireNonNull(endpointDir, "endpointDir");
            Objects.requireNonNull(hostfsDir, "hostfsDir");
            Objects.requireNonNull(shmFile, "shmFile");
        }
    }

    private UmlShmDisplayLayout() {}

    /**
     * Validates {@code instanceId} and {@code launchGeneration} and resolves the private display
     * layout under {@code runtimeDir} without touching the filesystem.
     */
    public static LayoutPaths resolve(
            Path runtimeDir, String instanceId, String launchGeneration) {
        if (runtimeDir == null) {
            throw new IllegalArgumentException("runtimeDir must not be null");
        }
        String validatedInstanceId = UmlGpuEndpointLayout.validateInstanceId(instanceId);
        String safeInstance =
                UmlGpuEndpointLayout.sanitizePathComponent(validatedInstanceId, "instanceId");
        String safeGen = UmlGpuEndpointLayout.sanitizeGeneration(launchGeneration);

        Path endpointDir =
                runtimeDir.resolve(DISPLAY_ENDPOINT_DIR_PREFIX + safeInstance + "-" + safeGen);
        Path normalizedParent = runtimeDir.toAbsolutePath().normalize();
        Path normalizedEndpoint = endpointDir.toAbsolutePath().normalize();
        if (!normalizedParent.equals(normalizedEndpoint.getParent())) {
            throw new IllegalArgumentException(
                    "resolved display endpoint directory escapes runtimeDir: " + launchGeneration);
        }

        Path hostfsDir = endpointDir.resolve(HOSTFS_SUBDIR_NAME);
        Path shmFile = hostfsDir.resolve(SHM_FILE_NAME);
        return new LayoutPaths(
                validatedInstanceId,
                launchGeneration.trim(),
                safeGen,
                endpointDir,
                hostfsDir,
                shmFile);
    }

    /**
     * Creates {@code <runtimeDir>/display-<safeInstance>-<safeGen>/} and {@code hostfs/} with
     * {@code 0700} permissions, creates {@code hostfs/display.shm} with {@code 0600} permissions,
     * and sizes it sparsely to {@code ringFileSizeBytes}.
     */
    public static LayoutPaths prepare(
            Path runtimeDir,
            String instanceId,
            String launchGeneration,
            long ringFileSizeBytes)
            throws IOException {
        if (ringFileSizeBytes < MIN_RING_FILE_SIZE_BYTES
                || ringFileSizeBytes > MAX_RING_FILE_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "ringFileSizeBytes must be in ["
                            + MIN_RING_FILE_SIZE_BYTES
                            + ", "
                            + MAX_RING_FILE_SIZE_BYTES
                            + "], got: "
                            + ringFileSizeBytes);
        }
        LayoutPaths paths = resolve(runtimeDir, instanceId, launchGeneration);
        createPrivateDirectory(paths.endpointDir());
        createPrivateDirectory(paths.hostfsDir());
        createSizedPrivateShmFile(paths.shmFile(), ringFileSizeBytes);
        return paths;
    }

    /**
     * Verifies that {@code path} exists and carries owner-only POSIX permissions ({@code 0700}
     * for directories, {@code 0600} for regular files) when supported by the filesystem.
     */
    public static boolean hasOwnerOnlyPermissions(Path path) {
        return UmlGpuEndpointLayout.hasOwnerOnlyPermissions(path);
    }

    /** Pure permission-set check for owner-only POSIX modes ({@code 0700} dir, {@code 0600} file). */
    public static boolean isOwnerOnlyPosixPermissions(
            Set<PosixFilePermission> permissions, boolean isDirectory) {
        return UmlGpuEndpointLayout.isOwnerOnlyPosixPermissions(permissions, isDirectory);
    }

    /**
     * Deletes {@code display.shm} and recursively removes {@code hostfs/} and {@code endpointDir}.
     * Idempotent and never throws on already-deleted directories.
     *
     * @return {@code true} iff the endpoint directory is absent after cleanup.
     */
    public static boolean cleanup(LayoutPaths paths) {
        if (paths == null) {
            return true;
        }
        try {
            Files.deleteIfExists(paths.shmFile());
        } catch (IOException ignored) {
            // Best-effort cleanup; caller observes Files.exists().
        }
        deleteTreeBestEffort(paths.hostfsDir());
        deleteTreeBestEffort(paths.endpointDir());
        return !Files.exists(paths.endpointDir());
    }

    private static void createPrivateDirectory(Path dir) throws IOException {
        if (supportsPosix(dir)) {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir.getParent());
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(DIR_MODE_0700));
            }
            Files.setPosixFilePermissions(dir, DIR_MODE_0700);
        } else {
            Files.createDirectories(dir);
            applyBestEffortNonPosixOwnerOnly(dir, true);
        }
    }

    private static void createSizedPrivateShmFile(Path shmFile, long ringFileSizeBytes)
            throws IOException {
        ByteBuffer singleZero = ByteBuffer.wrap(new byte[] {0});
        if (supportsPosix(shmFile)) {
            Files.deleteIfExists(shmFile);
            try (FileChannel channel =
                    FileChannel.open(
                            shmFile,
                            EnumSet.of(
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE),
                            PosixFilePermissions.asFileAttribute(FILE_MODE_0600))) {
                channel.position(ringFileSizeBytes - 1L);
                while (singleZero.hasRemaining()) {
                    channel.write(singleZero);
                }
                channel.force(true);
            }
            Files.setPosixFilePermissions(shmFile, FILE_MODE_0600);
        } else {
            try (FileChannel channel =
                    FileChannel.open(
                            shmFile,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE)) {
                channel.position(ringFileSizeBytes - 1L);
                while (singleZero.hasRemaining()) {
                    channel.write(singleZero);
                }
                channel.force(true);
            }
            applyBestEffortNonPosixOwnerOnly(shmFile, false);
        }
    }

    private static boolean supportsPosix(Path path) {
        try {
            return path.getFileSystem().supportedFileAttributeViews().contains("posix");
        } catch (UnsupportedOperationException ignored) {
            return false;
        }
    }

    private static void applyBestEffortNonPosixOwnerOnly(Path path, boolean isDirectory) {
        java.io.File file = path.toFile();
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
        if (isDirectory) {
            file.setExecutable(true, true);
        }
    }

    private static void deleteTreeBestEffort(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try {
            Files.walkFileTree(
                    root,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            try {
                                Files.deleteIfExists(file);
                            } catch (IOException ignored) {
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                            try {
                                Files.deleteIfExists(dir);
                            } catch (IOException ignored) {
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException exc) {
                            try {
                                Files.deleteIfExists(file);
                            } catch (IOException ignored) {
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ignored) {
            // Best-effort recursive cleanup.
        }
    }
}
