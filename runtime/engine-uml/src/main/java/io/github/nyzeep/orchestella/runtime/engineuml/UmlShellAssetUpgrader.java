package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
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
 *   <li>The shell's thin loaders in {@code /etc/profile.d/} or {@code /etc/orchestella/ashrc}.</li>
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
 * <p>Both the explicit mounted-root upgrader and the short-lived UML guest use the same files and
 * legacy hashes. The guest entry point never runs code from the mounted volume.
 */
public final class UmlShellAssetUpgrader {

    /**
     * SHA-256 of the W01/W02 {@code /etc/profile.d/20-orchestella-terminal-integration.sh} stub,
     * exactly as the previous provisioning build wrote it. Matching the whole file, rather than a
     * banner line, is what keeps a user who appended their own exports to that file safe.
     */
    private static final String LEGACY_TERMINAL_STUB_SHA256 =
            "eca275a521912cb904732e3b96042db6d02664ee7eda5f074ce62a5e472dd7f4";
    private static final String LEGACY_ALPINE_RC_SHA256 =
            "464369f8433e5360f22b874f2b2ee66a32d4460bc30021e92f25409a1cc913b6";

    private static final String GUEST_REFRESH_PREAMBLE = """
            #!/bin/busybox sh
            set -u
            umask 022

            fail() { printf '%s\\n' "$1" >&2; exit 1; }
            finish() { printf '%s\\n' "$1"; exit 0; }
            [ "$#" -ge 2 ] && [ "$#" -le 3 ] || fail shell-refresh-arguments
            root=$1
            bundle=$2
            bb=${3:-/bin/busybox}
            [ "$root" != / ] && [ -d "$root" ] && [ ! -L "$root" ] || fail shell-refresh-root
            [ -d "$bundle" ] && [ ! -L "$bundle" ] || fail shell-refresh-bundle

            staged_file=
            trap 'if [ -n "$staged_file" ]; then "$bb" rm -f "$staged_file" 2>/dev/null; fi' EXIT
            trap 'exit 1' HUP INT TERM

            file_digest() {
                local digest
                digest=$("$bb" sha256sum 2>/dev/null < "$1") || return 1
                printf '%s\\n' "${digest%% *}"
            }

            verify_asset() {
                local source digest
                source=$bundle/$1
                [ -f "$source" ] && [ ! -L "$source" ] || fail shell-refresh-bundle
                digest=$(file_digest "$source") || fail shell-refresh-bundle
                [ "$digest" = "$2" ] || fail shell-refresh-bundle
            }

            check_directory() {
                local directory
                directory=$root/$1
                if [ -L "$directory" ] || { [ -e "$directory" ] && [ ! -d "$directory" ]; }; then
                    finish USER_MODIFIED
                fi
            }

            install_asset() {
                local target
                target=$2
                "$bb" mkdir -p "${target%/*}" 2>/dev/null || fail shell-refresh-write
                staged_file=$("$bb" mktemp "${target%/*}/.orchestella-shell.XXXXXX" 2>/dev/null) \
                    || fail shell-refresh-write
                "$bb" cp "$1" "$staged_file" 2>/dev/null \
                    && "$bb" chmod 0644 "$staged_file" 2>/dev/null \
                    && "$bb" mv -f "$staged_file" "$target" 2>/dev/null || fail shell-refresh-write
                staged_file=
                changed=1
            }

            refresh_one() {
                local relative target current recorded key value
                relative=$1
                target=$root/$relative
                if [ -L "$target" ] || { [ -e "$target" ] && [ ! -f "$target" ]; }; then
                    user_modified=1
                    return
                fi
                if [ -f "$target" ]; then
                    current=$(file_digest "$target") || fail shell-refresh-read
                    [ "$current" != "$2" ] || return 0
                    recorded=
                    if [ -f "$stamp" ]; then
                        while IFS='=' read -r key value; do
                            if [ "$key" = "$relative" ]; then recorded=$value; fi
                        done 2>/dev/null < "$stamp" || fail shell-refresh-read
                    fi
                    if [ "$current" != "${recorded:-$3}" ]; then
                        user_modified=1
                        return
                    fi
                fi
                install_asset "$bundle/$relative" "$target"
            }

            check_directory etc
            check_directory etc/orchestella
            check_directory etc/orchestella/shell
            """;

    private UmlShellAssetUpgrader() {}

    /** Stages a BusyBox entry point and its authoritative payload for an exclusive mounted root. */
    public static void stageGuestRefresh(Path bundleDir, UmlDistroRuntimeProfile runtimeProfile)
            throws IOException {
        boolean nativeSystemd = runtimeProfile.usesNativeSystemdInit();
        List<Entry> entries = managedEntries(runtimeProfile);
        Files.createDirectories(bundleDir);
        if (!Files.isDirectory(bundleDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Shell refresh stage must be an ordinary directory");
        }
        String stampName = UmlGuestShellAssets.STAMP_FILE;
        String stampContent = stampBody(entries);
        String stampHash = sha256Hex(stampContent.getBytes(StandardCharsets.UTF_8));
        Files.write(
                bundleDir.resolve(stampName),
                stampContent.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW);

        StringBuilder script = new StringBuilder(GUEST_REFRESH_PREAMBLE);
        if (nativeSystemd) {
            script.append("check_directory etc/profile.d\n");
        }
        script.append("disable=$root/etc/orchestella/shell/").append(UmlGuestShellAssets.DISABLE_MARKER)
                .append("\nif [ -e \"$disable\" ] || [ -L \"$disable\" ]; then finish DISABLED; fi\n")
                .append("stamp=$root/etc/orchestella/shell/").append(stampName).append('\n')
                .append("if [ -L \"$stamp\" ] || { [ -e \"$stamp\" ] && [ ! -f \"$stamp\" ]; }; then\n")
                .append("    finish USER_MODIFIED\nfi\n")
                .append("verify_asset '").append(stampName).append("' '").append(stampHash).append("'\n");
        StringBuilder refresh = new StringBuilder("changed=0\nuser_modified=0\n");
        for (Entry entry : entries) {
            Path staged = bundleDir.resolve(entry.relative());
            Files.createDirectories(staged.getParent());
            byte[] contentBytes = entry.content().getBytes(StandardCharsets.UTF_8);
            Files.write(staged, contentBytes, StandardOpenOption.CREATE_NEW);
            String digest = sha256Hex(contentBytes);
            String assetAndDigest = "'" + entry.relative() + "' '" + digest + "'";
            script.append("verify_asset ").append(assetAndDigest).append('\n');
            refresh.append("refresh_one ").append(assetAndDigest)
                    .append(" '").append(entry.legacyHash()).append("'\n");
        }
        script.append(refresh)
                .append("previous=\nif [ -f \"$stamp\" ]; then\n")
                .append("    previous=$(file_digest \"$stamp\") || fail shell-refresh-read\nfi\n")
                .append("if [ \"$previous\" != '").append(stampHash).append("' ]; then\n")
                .append("    install_asset \"$bundle/").append(stampName).append("\" \"$stamp\"\nfi\n")
                .append("[ \"$user_modified\" = 0 ] || finish USER_MODIFIED\n")
                .append("[ \"$changed\" = 0 ] || finish UPDATED\nfinish CURRENT\n");
        Files.write(
                bundleDir.resolve("refresh.sh"),
                script.toString().getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW);
    }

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

    /** One managed file and the exact legacy hash eligible for replacement, if any. */
    private record Entry(String relative, String content, String legacyHash) {}

    /**
     * Refreshes the managed shell bundle under an already-mounted (or extracted) guest root.
     *
     * @param rootDir directory that contains {@code etc/}; must already exist
     */
    public static RefreshResult applyToMountedRoot(Path rootDir, UmlDistroRuntimeProfile profile)
            throws IOException {
        Objects.requireNonNull(profile, "profile");
        List<Entry> entries = managedEntries(profile);
        return applyToMountedRoot(rootDir, profile.usesNativeSystemdInit(), entries);
    }

    public static RefreshResult applyToMountedRoot(Path rootDir) throws IOException {
        return applyToMountedRoot(rootDir, true, managedEntries(true));
    }

    private static RefreshResult applyToMountedRoot(Path rootDir, boolean systemd, List<Entry> entries)
            throws IOException {
        Objects.requireNonNull(rootDir, "rootDir");
        if (!Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("shell asset refresh target root does not exist: " + rootDir);
        }
        String bundleVersion = UmlGuestShellAssets.bundleVersion();
        Path shellDir = rootDir.resolve("etc/orchestella/shell");
        Path profileDir = rootDir.resolve("etc/profile.d");
        if (!isManagedDirectory(rootDir, shellDir)
                || (systemd && !isManagedDirectory(rootDir, profileDir))) {
            return new RefreshResult(
                    bundleVersion,
                    List.of(),
                    List.of(),
                    systemd ? List.of("etc/orchestella/shell", "etc/profile.d")
                            : List.of("etc/orchestella/shell"),
                    false);
        }
        if (Files.exists(
                shellDir.resolve(UmlGuestShellAssets.DISABLE_MARKER), LinkOption.NOFOLLOW_LINKS)) {
            return new RefreshResult(bundleVersion, List.of(), List.of(), List.of(), true);
        }

        Path stampFile = shellDir.resolve(UmlGuestShellAssets.STAMP_FILE);
        if (Files.exists(stampFile, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(stampFile, LinkOption.NOFOLLOW_LINKS)) {
            return new RefreshResult(bundleVersion, List.of(), List.of(),
                    List.of("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE), false);
        }
        Map<String, String> stamp = readStamp(stampFile);
        List<String> refreshed = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        List<String> userModified = new ArrayList<>();

        Files.createDirectories(shellDir);
        if (systemd) {
            Files.createDirectories(profileDir);
        }
        for (Entry entry : entries) {
            String relative = entry.relative();
            Path target = rootDir.resolve(relative);
            switch (syncFile(entry, target, stamp.get(relative))) {
                case REFRESHED -> refreshed.add(relative);
                case UNCHANGED -> unchanged.add(relative);
                case USER_MODIFIED -> userModified.add(relative);
            }
        }

        writeManagedStamp(stampFile, entries);
        return new RefreshResult(bundleVersion, refreshed, unchanged, userModified, false);
    }

    /**
     * The stamp body written next to the installed bundle. Fresh provisioning writes the same
     * bytes, so the first refresh on a new volume recognises every file as Orchestella-installed
     * instead of guessing from legacy fingerprints.
     */
    public static String stampBody() {
        return stampBody(managedEntries(true));
    }

    /** Includes the shell loader used by the supplied distro profile. */
    public static String stampBody(UmlDistroRuntimeProfile runtimeProfile) {
        return stampBody(managedEntries(runtimeProfile));
    }

    private static String stampBody(List<Entry> entries) {
        StringBuilder body = new StringBuilder();
        body.append("version=").append(UmlGuestShellAssets.bundleVersion()).append('\n');
        for (Entry entry : entries) {
            body.append(entry.relative())
                    .append('=')
                    .append(sha256Hex(entry.content().getBytes(StandardCharsets.UTF_8)))
                    .append('\n');
        }
        return body.toString();
    }

    private static List<Entry> managedEntries(UmlDistroRuntimeProfile runtimeProfile) {
        boolean nativeSystemd = runtimeProfile.usesNativeSystemdInit();
        if (!nativeSystemd && !"alpine".equals(runtimeProfile.distroId())) {
            throw new IllegalArgumentException("Unsupported profile for shell refresh");
        }
        return managedEntries(nativeSystemd);
    }

    private static List<Entry> managedEntries(boolean nativeSystemd) {
        List<Entry> entries = new ArrayList<>();
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            entries.add(new Entry(
                    "etc/orchestella/shell/" + asset.fileName(), asset.content(), ""));
        }
        if (nativeSystemd) {
            entries.add(new Entry(
                    "etc/profile.d/00-orchestella-env.sh", UmlGuestShellAssets.profileEnvLoader(), ""));
            entries.add(new Entry(
                    "etc/profile.d/10-orchestella-graphics.sh",
                    UmlGuestShellAssets.profileGraphicsLoader(), ""));
            entries.add(new Entry(
                    "etc/profile.d/20-orchestella-terminal-integration.sh",
                    UmlGuestShellAssets.profileLoader(), LEGACY_TERMINAL_STUB_SHA256));
        } else {
            entries.add(new Entry("etc/orchestella/ashrc", UmlGuestShellAssets.alpineRc(),
                    LEGACY_ALPINE_RC_SHA256));
        }
        return List.copyOf(entries);
    }

    private static boolean isManagedDirectory(Path rootDir, Path directory) {
        Path current = rootDir;
        for (Path part : rootDir.relativize(directory)) {
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
        }
        return true;
    }

    private enum Outcome {
        REFRESHED,
        UNCHANGED,
        USER_MODIFIED
    }

    private static Outcome syncFile(Entry entry, Path path, String recordedHash) throws IOException {
        byte[] wanted = entry.content().getBytes(StandardCharsets.UTF_8);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            writeAtomically(path, wanted);
            return Outcome.REFRESHED;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return Outcome.USER_MODIFIED;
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
        if (recordedHash == null && entry.legacyHash().equals(currentHash)) {
            writeAtomically(path, wanted);
            return Outcome.REFRESHED;
        }
        return Outcome.USER_MODIFIED;
    }

    private static void writeAtomically(Path target, byte[] content) throws IOException {
        Path next = Files.createTempFile(target.getParent(), ".orchestella-shell.", ".next");
        try {
            Files.write(next, content);
            try {
                Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rw-r--r--"));
            } catch (UnsupportedOperationException unsupported) {
                // The explicit mounted-root interface also runs on Windows.
            }
            try {
                Files.move(next, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(next, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(next);
        }
    }

    private static void writeManagedStamp(Path stampFile, List<Entry> entries) throws IOException {
        byte[] wanted = stampBody(entries).getBytes(StandardCharsets.UTF_8);
        if (!Files.isRegularFile(stampFile, LinkOption.NOFOLLOW_LINKS)
                || !Arrays.equals(wanted, Files.readAllBytes(stampFile))) {
            writeAtomically(stampFile, wanted);
        }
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
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return UmlGuestShellAssets.formatHex(digest, digest.length);
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 unavailable", missing);
        }
    }
}
