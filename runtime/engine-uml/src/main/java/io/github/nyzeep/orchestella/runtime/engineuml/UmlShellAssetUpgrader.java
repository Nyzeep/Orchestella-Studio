package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Non-destructive refresh of the managed shell bundle on a root volume that was provisioned by an
 * older build (W03-01).
 *
 * <p>Only two kinds of paths are ever written:
 * <ul>
 *   <li>{@code /etc/orchestella/shell/*} - the managed bundle itself;</li>
 *   <li>{@code /etc/profile.d/00-orchestella-env.sh} and
 *       {@code /etc/profile.d/20-orchestella-terminal-integration.sh} - the thin loaders.</li>
 * </ul>
 *
 * <p>User-owned paths ({@code /root/.bashrc}, {@code /root/.profile}, {@code /home/**},
 * {@code /etc/passwd}, {@code /etc/orchestella/instance-user}) are never opened for writing.
 *
 * <p>Safety rules, in order:
 * <ol>
 *   <li>a managed directory is a symlink, or resolves outside the target root -&gt; refuse to
 *       write anything, so a refresh can never escape the volume;</li>
 *   <li>{@code /etc/orchestella/shell/user-disabled} exists -&gt; touch nothing at all;</li>
 *   <li>target content already equals the new content -&gt; leave it byte-identical;</li>
 *   <li>the stamp file records the hash of a file Orchestella installed and the file still
 *       matches that hash -&gt; refresh it;</li>
 *   <li>no stamp (a pre-W03-01 volume): refresh only the exact legacy stub bytes this class knows
 *       about, never an arbitrary or user-extended file;</li>
 *   <li>anything else -&gt; the user edited the file; report it and leave it alone.</li>
 * </ol>
 *
 * <p>Every write goes through a {@code .next} sibling followed by an atomic move, so an
 * interrupted refresh leaves the previous file intact.
 *
 * <p>Trigger: this is called from the explicit guest-component upgrade path
 * ({@code IsolatedQaExecutionEntry.applyGuestComponentUpgrade}) after the feature bundle swap. A
 * plain instance launch does not call it: Android has no host-side ext4 writer, so a volume that
 * predates this build converges on its next explicit upgrade, while a volume provisioned by this
 * build is already current and self-consistent.
 */
public final class UmlShellAssetUpgrader {

    /**
     * SHA-256 of the W01/W02 {@code /etc/profile.d/20-orchestella-terminal-integration.sh} stub,
     * exactly as the previous provisioning build wrote it. Matching the whole file, rather than a
     * banner line, is what keeps a user who appended their own exports to that file safe.
     */
    private static final String LEGACY_TERMINAL_STUB_SHA256 =
            "eca275a521912cb904732e3b96042db6d02664ee7eda5f074ce62a5e472dd7f4";

    private UmlShellAssetUpgrader() {}

    /**
     * Outcome of one refresh pass. Paths are guest-relative so a caller can log or assert on them
     * without knowing the mount point.
     */
    public record RefreshResult(
            String bundleVersion,
            List<String> refreshed,
            List<String> unchanged,
            List<String> skippedUserModified,
            boolean skippedByUserFlag) {
        public RefreshResult {
            Objects.requireNonNull(bundleVersion, "bundleVersion");
            refreshed = List.copyOf(Objects.requireNonNull(refreshed, "refreshed"));
            unchanged = List.copyOf(Objects.requireNonNull(unchanged, "unchanged"));
            skippedUserModified =
                    List.copyOf(Objects.requireNonNull(skippedUserModified, "skippedUserModified"));
        }

        /** True when the volume already carried the current bundle. */
        public boolean isNoOp() {
            return refreshed.isEmpty() && skippedUserModified.isEmpty();
        }
    }

    /** One managed file: guest-relative key, exact bytes, and whether legacy bytes may be replaced. */
    private record Entry(String relative, String content, boolean allowLegacy) {}

    /** An entry bound to the absolute path under the mounted root. */
    private record Target(Entry entry, Path path) {}

    /**
     * Refreshes the managed shell bundle under an already-mounted (or extracted) guest root.
     *
     * @param rootDir directory that contains {@code etc/}; must already exist
     */
    public static RefreshResult applyToMountedRoot(Path rootDir) throws IOException {
        Objects.requireNonNull(rootDir, "rootDir");
        if (!Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("shell asset refresh target root does not exist: " + rootDir);
        }
        String bundleVersion = UmlGuestShellAssets.bundleVersion();
        Path shellDir = rootDir.resolve("etc/orchestella/shell");
        Path profileDir = rootDir.resolve("etc/profile.d");
        if (!isContained(rootDir, shellDir) || !isContained(rootDir, profileDir)) {
            return new RefreshResult(
                    bundleVersion,
                    List.of(),
                    List.of(),
                    List.of("etc/orchestella/shell", "etc/profile.d"),
                    false);
        }
        if (Files.exists(
                shellDir.resolve(UmlGuestShellAssets.DISABLE_MARKER), LinkOption.NOFOLLOW_LINKS)) {
            return new RefreshResult(bundleVersion, List.of(), List.of(), List.of(), true);
        }

        Map<String, String> stamp = readStamp(shellDir.resolve(UmlGuestShellAssets.STAMP_FILE));
        List<String> refreshed = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        List<String> userModified = new ArrayList<>();

        Files.createDirectories(shellDir);
        Files.createDirectories(profileDir);
        for (Entry entry : managedEntries()) {
            String relative = entry.relative();
            Path target = rootDir.resolve(relative);
            switch (syncFile(entry, target, stamp.get(relative))) {
                case REFRESHED -> refreshed.add(relative);
                case UNCHANGED -> unchanged.add(relative);
                case USER_MODIFIED -> userModified.add(relative);
            }
        }

        writeManagedStamp(shellDir.resolve(UmlGuestShellAssets.STAMP_FILE));
        return new RefreshResult(bundleVersion, refreshed, unchanged, userModified, false);
    }

    /**
     * The stamp body written next to the installed bundle. Fresh provisioning writes the same
     * bytes, so the first refresh on a new volume recognises every file as Orchestella-installed
     * instead of guessing from legacy fingerprints.
     */
    public static String stampBody() {
        StringBuilder body = new StringBuilder();
        body.append("version=").append(UmlGuestShellAssets.bundleVersion()).append('\n');
        for (Entry entry : managedEntries()) {
            body.append(entry.relative())
                    .append('=')
                    .append(sha256Hex(entry.content().getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        return body.toString();
    }

    private static List<Entry> managedEntries() {
        List<Entry> entries = new ArrayList<>();
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            entries.add(new Entry(
                    "etc/orchestella/shell/" + asset.fileName(), asset.content(), false));
        }
        entries.add(new Entry(
                "etc/profile.d/00-orchestella-env.sh",
                UmlGuestShellAssets.profileEnvLoader(),
                false));
        entries.add(new Entry(
                "etc/profile.d/20-orchestella-terminal-integration.sh",
                UmlGuestShellAssets.profileLoader(),
                true));
        return List.copyOf(entries);
    }

    /**
     * True when {@code path} is safe to write: it is not a symlink, and its nearest existing
     * ancestor still lives inside {@code rootDir} after resolving real paths.
     */
    private static boolean isContained(Path rootDir, Path path) throws IOException {
        if (Files.isSymbolicLink(path)) {
            return false;
        }
        Path realRoot = rootDir.toRealPath();
        Path existing = path;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return false;
        }
        return existing.toRealPath(LinkOption.NOFOLLOW_LINKS).startsWith(realRoot);
    }

    private enum Outcome {
        REFRESHED,
        UNCHANGED,
        USER_MODIFIED
    }

    private static Outcome syncFile(Entry entry, Path path, String recordedHash) throws IOException {
        if (Files.isSymbolicLink(path)) {
            // A symlinked managed path is a user decision (dotfile manager); never write through it.
            return Outcome.USER_MODIFIED;
        }
        byte[] wanted = entry.content().getBytes(StandardCharsets.UTF_8);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            writeAtomically(path, wanted);
            return Outcome.REFRESHED;
        }
        byte[] current = Files.readAllBytes(path);
        if (Arrays.equals(current, wanted)) {
            return Outcome.UNCHANGED;
        }
        String currentHash = sha256Hex(current);
        if (recordedHash != null && recordedHash.equals(currentHash)) {
            writeAtomically(path, wanted);
            return Outcome.REFRESHED;
        }
        if (recordedHash == null && entry.allowLegacy()
                && LEGACY_TERMINAL_STUB_SHA256.equals(currentHash)) {
            writeAtomically(path, wanted);
            return Outcome.REFRESHED;
        }
        return Outcome.USER_MODIFIED;
    }

    private static void writeAtomically(Path target, byte[] content) throws IOException {
        Path next = target.resolveSibling(target.getFileName() + ".next");
        Files.write(
                next,
                content,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE);
        try {
            Files.move(next, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(next, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeManagedStamp(Path stampFile) throws IOException {
        if (Files.isSymbolicLink(stampFile)) {
            return;
        }
        writeAtomically(stampFile, stampBody().getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> readStamp(Path stampFile) {
        Map<String, String> stamp = new LinkedHashMap<>();
        if (!Files.isRegularFile(stampFile, LinkOption.NOFOLLOW_LINKS)) {
            return stamp;
        }
        try {
            for (String line : Files.readAllLines(stampFile, StandardCharsets.UTF_8)) {
                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String key = line.substring(0, separator).trim();
                String value = line.substring(separator + 1).trim();
                if (!key.isEmpty()) {
                    stamp.put(key, value);
                }
            }
        } catch (IOException unreadable) {
            // A corrupt stamp only downgrades us to the legacy-fingerprint path.
            return new LinkedHashMap<>();
        }
        return stamp;
    }

    private static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable", missing);
        }
    }
}
