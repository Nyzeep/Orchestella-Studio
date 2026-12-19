package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Single-source naming and private directory layout contract for one per-instance, per-generation
 * UML GPU host backend endpoint under {@code <runtimeDir>/gpu-<safeInstance>-<safeGen>/}.
 *
 * <p>Enforces owner-only POSIX permissions ({@code 0700} directories, {@code 0600} token file)
 * whenever the host filesystem supports POSIX attributes, validates identifiers and hex tokens
 * fail-closed, and zero-overwrites {@code gpu.token} before deletion during cleanup.
 */
public final class UmlGpuEndpointLayout {
    public static final String GPU_ENDPOINT_DIR_PREFIX = "gpu-";
    public static final String TOKEN_FILE_NAME = "gpu.token";
    public static final String READY_FILE_NAME = "gpu.ready";
    public static final String HOSTFS_SUBDIR_NAME = "hostfs";
    public static final String PROBE_OUT_FILE_NAME = "gpu.probe.json";
    public static final String COMPOSITE_SOCKET_FILE_NAME = "c.sock";
    public static final String SHORT_SOCKET_DIR_PREFIX = "ug-";
    public static final int MAX_UNIX_SUN_PATH_BYTES = 107;
    public static final int AUTH_TOKEN_HEX_LENGTH = 64;

    private static final Set<PosixFilePermission> DIR_MODE_0700 =
            EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE);

    private static final Set<PosixFilePermission> FILE_MODE_0600 =
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

    /** Immutable resolved paths for one {@code (instanceId, launchGeneration)} GPU endpoint. */
    public record EndpointPaths(
            String instanceId,
            String launchGeneration,
            String safeGeneration,
            Path endpointDir,
            Path tokenFile,
            Path readyFile,
            Path hostfsDir,
            Path probeOutFile,
            Path compositeSocketFile) {
        /** Legacy 8-argument constructor preserving binary/source compatibility. */
        public EndpointPaths(
                String instanceId,
                String launchGeneration,
                String safeGeneration,
                Path endpointDir,
                Path tokenFile,
                Path readyFile,
                Path hostfsDir,
                Path probeOutFile) {
            this(
                    instanceId,
                    launchGeneration,
                    safeGeneration,
                    endpointDir,
                    tokenFile,
                    readyFile,
                    hostfsDir,
                    probeOutFile,
                    null);
        }

        public EndpointPaths {
            Objects.requireNonNull(instanceId, "instanceId");
            Objects.requireNonNull(launchGeneration, "launchGeneration");
            Objects.requireNonNull(safeGeneration, "safeGeneration");
            Objects.requireNonNull(endpointDir, "endpointDir");
            Objects.requireNonNull(tokenFile, "tokenFile");
            Objects.requireNonNull(readyFile, "readyFile");
            Objects.requireNonNull(hostfsDir, "hostfsDir");
            Objects.requireNonNull(probeOutFile, "probeOutFile");
        }
    }

    private UmlGpuEndpointLayout() {}

    /**
     * Validates {@code instanceId} and {@code launchGeneration} and resolves the private endpoint
     * layout under {@code runtimeDir} without touching the filesystem.
     */
    public static EndpointPaths resolve(
            Path runtimeDir, String instanceId, String launchGeneration) {
        return resolveInternal(runtimeDir, null, instanceId, launchGeneration, false);
    }

    /**
     * Resolves the private endpoint layout and enforces the 107-byte {@code sun_path} limit for
     * {@code compositeSocketFile}, falling back to a deterministic SHA-256-shortened {@code 0700}
     * directory under {@code cacheDir} when {@code runtimeDir} is too deep.
     */
    public static EndpointPaths resolve(
            Path runtimeDir, Path cacheDir, String instanceId, String launchGeneration) {
        return resolveInternal(runtimeDir, cacheDir, instanceId, launchGeneration, true);
    }

    private static EndpointPaths resolveInternal(
            Path runtimeDir,
            Path cacheDir,
            String instanceId,
            String launchGeneration,
            boolean requireCompositeSocket) {
        if (runtimeDir == null) {
            throw new IllegalArgumentException("runtimeDir must not be null");
        }
        String validatedInstanceId = validateInstanceId(instanceId);
        String safeInstance = sanitizePathComponent(validatedInstanceId, "instanceId");
        String safeGen = sanitizeGeneration(launchGeneration);

        Path endpointDir =
                runtimeDir.resolve(GPU_ENDPOINT_DIR_PREFIX + safeInstance + "-" + safeGen);
        Path normalizedParent = runtimeDir.toAbsolutePath().normalize();
        Path normalizedEndpoint = endpointDir.toAbsolutePath().normalize();
        if (!normalizedParent.equals(normalizedEndpoint.getParent())) {
            throw new IllegalArgumentException(
                    "resolved GPU endpoint directory escapes runtimeDir: " + launchGeneration);
        }

        Path primarySocket = endpointDir.resolve(COMPOSITE_SOCKET_FILE_NAME);
        Path compositeSocket = null;
        if (isValidUnixSocketPath(primarySocket)) {
            compositeSocket = primarySocket;
        } else if (cacheDir != null) {
            String shortTag =
                    sha256HexUtf8(validatedInstanceId + "\0" + safeGen).substring(0, 12);
            Path fallbackParent = cacheDir.resolve(SHORT_SOCKET_DIR_PREFIX + shortTag);
            Path normalizedCache = cacheDir.toAbsolutePath().normalize();
            Path normalizedFallbackParent = fallbackParent.toAbsolutePath().normalize();
            if (!normalizedCache.equals(normalizedFallbackParent.getParent())) {
                throw new IllegalArgumentException(
                        "resolved composite socket fallback directory escapes cacheDir");
            }
            Path fallbackSocket = fallbackParent.resolve(COMPOSITE_SOCKET_FILE_NAME);
            if (isValidUnixSocketPath(fallbackSocket)) {
                compositeSocket = fallbackSocket;
            }
        }
        if (requireCompositeSocket && compositeSocket == null) {
            throw new IllegalArgumentException(
                    "composite socket path exceeds "
                            + MAX_UNIX_SUN_PATH_BYTES
                            + "-byte sun_path limit");
        }

        return new EndpointPaths(
                validatedInstanceId,
                launchGeneration.trim(),
                safeGen,
                endpointDir,
                endpointDir.resolve(TOKEN_FILE_NAME),
                endpointDir.resolve(READY_FILE_NAME),
                endpointDir.resolve(HOSTFS_SUBDIR_NAME),
                endpointDir.resolve(PROBE_OUT_FILE_NAME),
                compositeSocket);
    }

    /** Returns {@code true} iff {@code socketPath}'s normalized UTF-8 path fits in {@code sun_path}. */
    public static boolean isValidUnixSocketPath(Path socketPath) {
        if (socketPath == null) {
            return false;
        }
        String raw = socketPath.toString();
        if (raw.isEmpty() || raw.indexOf('\0') >= 0) {
            return false;
        }
        byte[] utf8 = socketPath.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8);
        return utf8.length > 0 && utf8.length <= MAX_UNIX_SUN_PATH_BYTES;
    }

    /**
     * Validates {@code hexToken} fail-closed, creates {@code <runtimeDir>/gpu-<safeGen>} and
     * {@code hostfs/} with {@code 0700} permissions, and writes {@code gpu.token} with {@code 0600}
     * permissions.
     */
    public static EndpointPaths prepare(
            Path runtimeDir, String instanceId, String launchGeneration, String hexToken)
            throws IOException {
        return prepareInternal(runtimeDir, null, instanceId, launchGeneration, hexToken, false);
    }

    /** Prepares the endpoint layout including a {@code 0700} parent for {@code compositeSocketFile}. */
    public static EndpointPaths prepare(
            Path runtimeDir,
            Path cacheDir,
            String instanceId,
            String launchGeneration,
            String hexToken)
            throws IOException {
        return prepareInternal(runtimeDir, cacheDir, instanceId, launchGeneration, hexToken, true);
    }

    private static EndpointPaths prepareInternal(
            Path runtimeDir,
            Path cacheDir,
            String instanceId,
            String launchGeneration,
            String hexToken,
            boolean requireCompositeSocket)
            throws IOException {
        if (!isValidHexToken(hexToken)) {
            throw new IllegalArgumentException(
                    "auth token must be exactly "
                            + AUTH_TOKEN_HEX_LENGTH
                            + " lowercase hex characters");
        }
        EndpointPaths paths =
                resolveInternal(
                        runtimeDir, cacheDir, instanceId, launchGeneration, requireCompositeSocket);
        createPrivateDirectory(paths.endpointDir());
        createPrivateDirectory(paths.hostfsDir());
        if (paths.compositeSocketFile() != null) {
            Path socketParent = paths.compositeSocketFile().getParent();
            if (socketParent != null && !socketParent.equals(paths.endpointDir())) {
                createPrivateDirectory(socketParent);
            }
        }
        writePrivateTokenFile(paths.tokenFile(), hexToken);
        return paths;
    }

    /**
     * Creates only the {@code 0700} endpoint directory needed to hold {@code gpu.probe.json}
     * during an isolated preflight probe.
     */
    public static EndpointPaths prepareProbeDirectory(
            Path runtimeDir, String instanceId, String launchGeneration) throws IOException {
        EndpointPaths paths = resolve(runtimeDir, instanceId, launchGeneration);
        createPrivateDirectory(paths.endpointDir());
        return paths;
    }

    /**
     * Returns {@code true} iff {@code hexToken} is exactly {@value #AUTH_TOKEN_HEX_LENGTH}
     * lowercase hexadecimal characters ({@code [0-9a-f]}).
     */
    public static boolean isValidHexToken(String hexToken) {
        if (hexToken == null || hexToken.length() != AUTH_TOKEN_HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < hexToken.length(); i++) {
            char c = hexToken.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lowerHex = c >= 'a' && c <= 'f';
            if (!digit && !lowerHex) {
                return false;
            }
        }
        return true;
    }

    /**
     * Verifies that {@code path} exists and carries owner-only POSIX permissions ({@code 0700}
     * for directories, {@code 0600} for regular files) when supported by the filesystem.
     */
    public static boolean hasOwnerOnlyPermissions(Path path) {
        if (path == null || !Files.exists(path)) {
            return false;
        }
        PosixFileAttributeView view =
                Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (view == null) {
            return true;
        }
        try {
            Set<PosixFilePermission> perms = view.readAttributes().permissions();
            return isOwnerOnlyPosixPermissions(perms, Files.isDirectory(path));
        } catch (UnsupportedOperationException ignored) {
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    /** Pure permission-set check for owner-only POSIX modes ({@code 0700} dir, {@code 0600} file). */
    public static boolean isOwnerOnlyPosixPermissions(
            Set<PosixFilePermission> permissions, boolean isDirectory) {
        if (permissions == null) {
            return false;
        }
        return isDirectory
                ? permissions.equals(DIR_MODE_0700)
                : permissions.equals(FILE_MODE_0600);
    }

    /**
     * Zero-overwrites {@code gpu.token} before deletion and recursively removes {@code hostfs/}
     * and {@code <endpointDir>}. Idempotent and never throws on already-deleted directories.
     *
     * @return {@code true} if the endpoint directory is absent after cleanup.
     */
    public static boolean cleanup(EndpointPaths paths) {
        if (paths == null) {
            return true;
        }
        zeroAndDeleteFile(paths.tokenFile());
        if (paths.compositeSocketFile() != null) {
            try {
                Files.deleteIfExists(paths.compositeSocketFile());
            } catch (IOException ignored) {
            }
            Path socketParent = paths.compositeSocketFile().getParent();
            if (socketParent != null && !socketParent.equals(paths.endpointDir())) {
                deleteTreeBestEffort(socketParent);
            }
        }
        deleteTreeBestEffort(paths.hostfsDir());
        deleteTreeBestEffort(paths.endpointDir());
        return !Files.exists(paths.endpointDir());
    }

    private static String sha256HexUtf8(String input) {
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    static String validateInstanceId(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            throw new IllegalArgumentException("instanceId must not be null or blank");
        }
        String trimmed = instanceId.trim();
        if (trimmed.contains("..")
                || trimmed.indexOf('/') >= 0
                || trimmed.indexOf('\\') >= 0
                || trimmed.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(
                    "instanceId contains disallowed path characters: " + instanceId);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("instanceId contains control characters");
            }
        }
        return trimmed;
    }

    static String sanitizeGeneration(String launchGeneration) {
        return sanitizePathComponent(launchGeneration, "launchGeneration");
    }

    static String sanitizePathComponent(String rawValue, String fieldName) {
        if (rawValue == null || rawValue.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        String trimmed = rawValue.trim();
        if (trimmed.contains("..")
                || trimmed.indexOf('/') >= 0
                || trimmed.indexOf('\\') >= 0
                || trimmed.indexOf('\0') >= 0
                || trimmed.startsWith(".")) {
            throw new IllegalArgumentException(
                    fieldName
                            + " contains disallowed path traversal characters: "
                            + rawValue);
        }
        StringBuilder out = new StringBuilder(trimmed.length());
        boolean hasAlnum = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException(fieldName + " contains control characters");
            }
            if ((c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')) {
                out.append(c);
                hasAlnum = true;
            } else if (c == '.' || c == '_' || c == '-') {
                out.append(c);
            } else {
                out.append('_');
            }
        }
        String sanitized = out.toString();
        if (!hasAlnum || sanitized.startsWith(".") || sanitized.contains("..")) {
            throw new IllegalArgumentException(
                    fieldName + " sanitized to unsafe value: " + rawValue);
        }
        return sanitized;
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

    private static void writePrivateTokenFile(Path tokenFile, String hexToken) throws IOException {
        byte[] bytes = hexToken.getBytes(StandardCharsets.US_ASCII);
        if (supportsPosix(tokenFile)) {
            if (Files.exists(tokenFile)) {
                zeroAndDeleteFile(tokenFile);
            }
            try (FileChannel channel =
                    FileChannel.open(
                            tokenFile,
                            EnumSet.of(
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE),
                            PosixFilePermissions.asFileAttribute(FILE_MODE_0600))) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    channel.write(buf);
                }
                channel.force(true);
            }
            Files.setPosixFilePermissions(tokenFile, FILE_MODE_0600);
        } else {
            Files.write(
                    tokenFile,
                    bytes,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
            applyBestEffortNonPosixOwnerOnly(tokenFile, false);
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

    private static void zeroAndDeleteFile(Path file) {
        if (file == null || !Files.exists(file)) {
            return;
        }
        try {
            if (Files.isRegularFile(file) && !Files.isSymbolicLink(file)) {
                long size = Files.size(file);
                if (size > 0L) {
                    int chunkSize = (int) Math.min(size, 4096L);
                    byte[] zeros = new byte[chunkSize];
                    try (FileChannel channel =
                            FileChannel.open(file, StandardOpenOption.WRITE)) {
                        long remaining = size;
                        while (remaining > 0L) {
                            int toWrite = (int) Math.min(remaining, zeros.length);
                            ByteBuffer buf = ByteBuffer.wrap(zeros, 0, toWrite);
                            while (buf.hasRemaining()) {
                                channel.write(buf);
                            }
                            remaining -= toWrite;
                        }
                        channel.force(true);
                    }
                }
            }
        } catch (IOException ignored) {
            // Best-effort overwrite before delete.
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // Best-effort cleanup; caller observes Files.exists().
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
