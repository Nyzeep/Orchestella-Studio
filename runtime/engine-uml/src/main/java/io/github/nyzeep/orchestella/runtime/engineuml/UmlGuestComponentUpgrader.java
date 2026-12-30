package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Explicit, atomic, recoverable component upgrader for previously provisioned native-systemd
 * UML root volumes (W02·04, reusable by Ubuntu in W02·05).
 *
 * <p>Upgrades only Orchestella-managed control components ({@code /usr/local/lib/orchestella/*},
 * {@code /etc/orchestella/feature-bundle-version}, {@code /var/lib/orchestella/provision/state},
 * and optionally {@code /usr/bin/orchestella-guest-agent}) using {@code .next} staging and
 * rollback backups, never modifying {@code /home} or {@code /etc/orchestella/instance-user}.
 */
public final class UmlGuestComponentUpgrader {

    private static final String FEATURE_DIR_REL = "usr/local/lib/orchestella";
    private static final String BUNDLE_VERSION_REL = "etc/orchestella/feature-bundle-version";
    private static final String PROVISION_STATE_REL = "var/lib/orchestella/provision/state";
    private static final String GUEST_AGENT_REL = "usr/bin/orchestella-guest-agent";
    private static final String STAGE_PREFIX = "/guest-assets";
    private static final String FORWARDER = "forward-connection.sh";
    // Only the exact 0755 systemd template shipped before TCP half-close support.
    private static final String LEGACY_FORWARDER =
            "0755:15eed58e5a3e183da2301fa8123bb13adce146d96229acf4884b28071f2ba9ef";

    private UmlGuestComponentUpgrader() {}

    /** The APK's managed feature files only. Do not change the boot agent or provisioning state. */
    public record Components(String instanceId, String seedSha256, UmlDistroRuntimeProfile profile,
                             GuestFeatureBundleExtractor.Bundle bundle) {
        public Components {
            if (!profile.usesNativeSystemdInit() || !instanceId.matches("[A-Za-z0-9_-]{1,128}")
                    || !seedSha256.matches("[a-f0-9]{64}")
                    || !profile.distroId().matches("[a-z0-9-]+")
                    || !profile.version().matches("[a-zA-Z0-9._-]+")) {
                throw new IllegalArgumentException("unsupported component target");
            }
            if (bundle.files().size() != GuestFeatureBundleExtractor.REQUIRED_FILES.size()
                    || !bundle.byName().keySet().equals(GuestFeatureBundleExtractor.REQUIRED_FILES)) {
                throw new IllegalArgumentException("unexpected component set");
            }
            StringBuilder manifest = new StringBuilder();
            for (var file : ordered(bundle)) {
                if (!file.sha256().equals(GuestFeatureBundleExtractor.sha256Hex(file.content()))) {
                    throw new IllegalArgumentException("invalid component digest");
                }
                manifest.append(entry(file)).append('\n');
            }
            if (!bundle.bundleSha256().equals(GuestFeatureBundleExtractor.sha256Hex(
                    manifest.toString().getBytes(StandardCharsets.US_ASCII)))) {
                throw new IllegalArgumentException("invalid component manifest");
            }
        }

        private static List<GuestFeatureBundleExtractor.ExtractedFile> ordered(
                GuestFeatureBundleExtractor.Bundle bundle) {
            return bundle.files().stream()
                    .sorted(Comparator.comparing(GuestFeatureBundleExtractor.ExtractedFile::fileName))
                    .toList();
        }

        private static String entry(GuestFeatureBundleExtractor.ExtractedFile file) {
            return file.fileName() + ":0" + Integer.toOctalString(file.modeOctal()) + ":" + file.sha256();
        }

        private String versionFile() {
            return "sha256=" + bundle.bundleSha256() + "\n";
        }

        private String versionEntry() {
            return "feature-bundle-version:0644:" + GuestFeatureBundleExtractor.sha256Hex(
                    versionFile().getBytes(StandardCharsets.US_ASCII));
        }

        // Separate from the feature bundle and its stable digest. Only the explicit
        // stopped-volume transaction can replace a previously installed F1 worker.
        private boolean managesForwarder() {
            return UmlPersistentGuestScripts.usesEditorRelay(profile);
        }

        private byte[] forwarder() {
            return UmlPersistentGuestScripts.agentForwardConnectionScript(profile).getBytes(StandardCharsets.UTF_8);
        }

        private List<String> entries() {
            List<String> lines = new ArrayList<>();
            for (var file : ordered(bundle)) lines.add(entry(file));
            lines.add(versionEntry());
            if (managesForwarder()) {
                lines.add(FORWARDER + ":0755:" + GuestFeatureBundleExtractor.sha256Hex(forwarder()));
            }
            return lines;
        }

        void stage(Path stage, boolean writeCopy) throws IOException {
            writeLines(stage.resolve("manifest"), entries());
            writeLines(stage.resolve("identity"), List.of(
                    "marker_version=1", "instance_id=" + instanceId, "distro_id=" + profile.distroId(),
                    "distro_version=" + profile.version(), "rootfs_sha256=" + seedSha256,
                    "kernel_profile=" + profile.profileDescriptor().profileId(), "format=RAW_SPARSE_EXT4"));
            if (writeCopy) {
                for (var file : bundle.files()) Files.write(stage.resolve(file.fileName()), file.content());
                Files.write(stage.resolve("feature-bundle-version"), versionFile().getBytes(StandardCharsets.US_ASCII));
                if (managesForwarder()) Files.write(stage.resolve(FORWARDER), forwarder());
            }
        }

        private static void writeLines(Path path, List<String> lines) throws IOException {
            Files.write(path, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.US_ASCII));
        }

        /** Require a complete, ordered inventory and the final marker, emitted only after unmount. */
        Inventory read(String console, String tag) throws IOException {
            List<String> lines = new ArrayList<>();
            for (String raw : console.split("\\R")) {
                String line = raw.trim();
                if (line.startsWith(tag)) lines.add(line.substring(tag.length()));
            }
            List<String> expected = entries();
            if (lines.size() != expected.size() + 1 || !"DONE".equals(lines.get(expected.size()))) {
                throw new IOException("incomplete component inventory");
            }
            List<String> changed = new ArrayList<>();
            StringBuilder actual = new StringBuilder();
            boolean complete = true;
            for (int i = 0; i < expected.size(); i++) {
                String name = expected.get(i).split(":")[0];
                String line = lines.get(i);
                if (!line.startsWith(name + ":")
                        || !line.substring(name.length() + 1).matches("missing|0[0-7]{3,4}:[a-f0-9]{64}")) {
                    throw new IOException("invalid component inventory");
                }
                if (!line.equals(expected.get(i))) {
                    if (name.equals(FORWARDER) && !line.equals(FORWARDER + ":" + LEGACY_FORWARDER)) {
                        throw new IOException("unrecognized guest forwarder");
                    }
                    changed.add(name);
                }
                if (i < bundle.files().size()) {
                    complete &= !line.endsWith(":missing");
                    actual.append(line).append('\n');
                }
            }
            return new Inventory(complete ? GuestFeatureBundleExtractor.sha256Hex(
                    actual.toString().getBytes(StandardCharsets.US_ASCII)) : "", changed);
        }
    }

    public record Inventory(String currentSha256, List<String> changedFiles) {
        public Inventory {
            changedFiles = List.copyOf(changedFiles);
        }
    }

    // Only the APK BusyBox runs. Never execute programs from the inspected root. With writeCopy
    // set the *whole* disk is disposable until the host has verified this boot and committed it.
    static String maintenanceCommand(boolean writeCopy, String tag) {
        if (!tag.matches("ORC_COMPONENT_[a-f0-9-]+ ")) throw new IllegalArgumentException("invalid tag");
        return """
                #!/bin/busybox sh
                set -eu
                b=/bin/busybox
                r=/mnt/target
                cleanup() {
                    "$b" umount "$r" 2>/dev/null || :
                    "$b" poweroff -f || :
                }
                trap cleanup EXIT
                "$b" mkdir -p /dev "$r"
                [ -b /dev/ubda ] || "$b" mknod -m 0660 /dev/ubda b 98 0
                mount_readonly() { "$b" mount -t ext4 -o ro,noload /dev/ubda "$r"; }
                wrong_identity() {
                    "$b" umount "$r"
                    printf '%sIDENTITY_MISMATCH\\n' '@@TAG@@'
                    trap - EXIT
                    "$b" poweroff -f
                    exit 0
                }
                trusted_dir() {
                    [ ! -L "$1" ] && [ -d "$1" ] || exit 1
                    [ "$("$b" stat -c %u "$1")" = 0 ]
                    perms=$("$b" stat -c %a "$1")
                    [ "$((0$perms & 0133))" -eq "$((0111))" ]
                }
                check_root() {
                    trusted_dir "$r"
                    for dir in etc etc/orchestella usr usr/local usr/local/lib; do
                        trusted_dir "$r/$dir"
                    done
                    marker="$r/etc/orchestella/provision-marker"
                    [ ! -L "$marker" ] && [ -f "$marker" ] || wrong_identity
                    [ "$("$b" stat -c %s "$marker")" -le 4096 ] || wrong_identity
                    while read -r key; do
                        [ "$("$b" grep -Fxc "$key" "$marker")" = 1 ] || wrong_identity
                        [ "$("$b" grep -c "^${key%%=*}=" "$marker")" = 1 ] || wrong_identity
                    done < /identity
                    dir="$r/usr/local/lib/orchestella"
                    [ ! -L "$dir" ]
                    if [ -e "$dir" ]; then trusted_dir "$dir"; fi
                }
                select_target() {
                    case "$name" in
                        feature-bundle-version|forward-connection.sh) file="$r/etc/orchestella/$name" ;;
                        *) file="$dir/$name" ;;
                    esac
                    [ ! -L "$file" ]
                    if [ -e "$file" ]; then
                        [ -f "$file" ]
                        [ "$("$b" stat -c %u:%g:%h "$file")" = 0:0:1 ]
                    fi
                }
                inspect() {
                    if [ ! -f "$file" ]; then
                        seen=missing
                    else
                        sum=$("$b" sha256sum < "$file")
                        bits=$("$b" stat -c %a "$file")
                        padded=$(printf '0%03o' "0$bits")
                        seen=$padded:${sum%% *}
                    fi
                }
                mount_readonly
                check_root
                @@UPDATE@@
                while IFS=: read -r name mode pin; do
                    select_target
                    inspect
                    printf '%s%s:%s\\n' '@@TAG@@' "$name" "$seen"
                done < /manifest
                "$b" umount "$r"
                printf '%sDONE\\n' '@@TAG@@'
                trap - EXIT
                "$b" poweroff -f
                """.replace("@@UPDATE@@", writeCopy ? UPDATE_COPY : "")
                .replace("@@LEGACY_FORWARDER@@", LEGACY_FORWARDER)
                .replace("@@TAG@@", tag);
    }

    private static final String UPDATE_COPY = """
            "$b" umount "$r"
            "$b" mount -t ext4 /dev/ubda "$r"
            check_root
            [ -d "$dir" ] || "$b" mkdir -m 0755 "$dir"
            while IFS=: read -r name mode pin; do
                select_target
                inspect
                if [ "$seen" != "$mode:$pin" ]; then
                    [ "$name" != forward-connection.sh ] || [ "$seen" = "@@LEGACY_FORWARDER@@" ] || exit 1
                    next="$file.next"
                    [ ! -e "$next" ] && [ ! -L "$next" ] || exit 1
                    "$b" cp "/$name" "$next"
                    "$b" chmod "$mode" "$next"
                    "$b" mv "$next" "$file"
                fi
                select_target
                inspect
                [ "$seen" = "$mode:$pin" ]
            done < /manifest
            "$b" sync
            "$b" umount "$r"
            mount_readonly
            check_root
            """;

    private record BackupEntry(Path target, byte[] originalContent, boolean existed) {}

    /**
     * Explicit upgrade plan describing managed target paths, preserved user paths,
     * and the fail-closed BusyBox shell script used to atomically swap components.
     */
    public record UpgradePlan(
            String distroId,
            String targetBundleSha256,
            boolean updatesGuestAgent,
            List<String> managedTargets,
            List<String> preservedPaths,
            String atomicUpgradeScript) {
        public UpgradePlan {
            distroId = Objects.requireNonNull(distroId, "distroId");
            targetBundleSha256 = Objects.requireNonNull(targetBundleSha256, "targetBundleSha256");
            managedTargets = List.copyOf(Objects.requireNonNull(managedTargets, "managedTargets"));
            preservedPaths = List.copyOf(Objects.requireNonNull(preservedPaths, "preservedPaths"));
            atomicUpgradeScript = Objects.requireNonNull(atomicUpgradeScript, "atomicUpgradeScript");
        }
    }

    /**
     * Builds an atomic upgrade plan scoped strictly to Orchestella-managed control components,
     * leaving {@code /home}, {@code /etc/passwd}, and {@code /etc/orchestella/instance-user} intact.
     */
    public static UpgradePlan buildUpgradePlan(
            UmlDistroRuntimeProfile runtimeProfile,
            GuestFeatureBundleExtractor.Bundle featureBundle,
            boolean includeGuestAgent,
            String mountRoot) {
        Objects.requireNonNull(runtimeProfile, "runtimeProfile");
        Objects.requireNonNull(featureBundle, "featureBundle");
        if (!runtimeProfile.usesNativeSystemdInit()) {
            throw new IllegalArgumentException(
                    "component upgrader requires native systemd runtime profile: " + runtimeProfile.distroId());
        }
        String cleanRoot = normalizeMountRoot(mountRoot);
        List<String> targets = new ArrayList<>();
        for (GuestFeatureBundleExtractor.ExtractedFile file : featureBundle.files()) {
            targets.add(cleanRoot + "/" + FEATURE_DIR_REL + "/" + file.fileName());
        }
        targets.add(cleanRoot + "/" + BUNDLE_VERSION_REL);
        targets.add(cleanRoot + "/" + PROVISION_STATE_REL);
        if (includeGuestAgent) {
            targets.add(cleanRoot + "/" + GUEST_AGENT_REL);
        }
        List<String> preserved = List.of(
                cleanRoot + "/home",
                cleanRoot + "/etc/orchestella/instance-user",
                cleanRoot + "/etc/passwd",
                cleanRoot + "/etc/group",
                cleanRoot + "/etc/shadow");

        String script = buildAtomicShellScript(cleanRoot, featureBundle, includeGuestAgent);
        return new UpgradePlan(
                runtimeProfile.distroId(),
                featureBundle.bundleSha256(),
                includeGuestAgent,
                targets,
                preserved,
                script);
    }

    /**
     * Applies an explicit atomic component upgrade against a mounted/extracted root directory,
     * rolling back modified managed files if any step throws, while never modifying {@code /home}
     * or existing user files/identity.
     */
    public static void applyToMountedRoot(
            Path rootDir,
            UmlDistroRuntimeProfile runtimeProfile,
            GuestFeatureBundleExtractor.Bundle featureBundle,
            byte[] guestAgentBinary)
            throws IOException {
        Objects.requireNonNull(rootDir, "rootDir");
        Objects.requireNonNull(runtimeProfile, "runtimeProfile");
        Objects.requireNonNull(featureBundle, "featureBundle");
        if (!runtimeProfile.usesNativeSystemdInit()) {
            throw new IllegalArgumentException("unsupported profile for component upgrade: " + runtimeProfile.distroId());
        }
        if (!Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("upgrade target root does not exist: " + rootDir);
        }
        if (guestAgentBinary != null && guestAgentBinary.length == 0) {
            throw new IllegalArgumentException("guestAgentBinary must not be empty when supplied");
        }
        Path homeDir = rootDir.resolve("home");
        if (Files.isSymbolicLink(homeDir)) {
            throw new IOException("refusing symlinked /home during component upgrade");
        }

        List<BackupEntry> backups = new ArrayList<>();
        try {
            Path featureDir = rootDir.resolve(FEATURE_DIR_REL);
            Files.createDirectories(featureDir);
            for (GuestFeatureBundleExtractor.ExtractedFile file : featureBundle.files()) {
                Path target = featureDir.resolve(file.fileName());
                replaceAtomicallyWithBackup(target, file.content(), backups);
            }
            Path bundleVerTarget = rootDir.resolve(BUNDLE_VERSION_REL);
            Files.createDirectories(bundleVerTarget.getParent());
            replaceAtomicallyWithBackup(
                    bundleVerTarget,
                    ("sha256=" + featureBundle.bundleSha256() + "\n").getBytes(StandardCharsets.UTF_8),
                    backups);

            Path provStateTarget = rootDir.resolve(PROVISION_STATE_REL);
            Files.createDirectories(provStateTarget.getParent());
            replaceAtomicallyWithBackup(
                    provStateTarget,
                    "version=2\nstatus=ready\nruntime=uml\n".getBytes(StandardCharsets.UTF_8),
                    backups);

            if (guestAgentBinary != null) {
                Path agentTarget = rootDir.resolve(GUEST_AGENT_REL);
                Files.createDirectories(agentTarget.getParent());
                replaceAtomicallyWithBackup(agentTarget, guestAgentBinary, backups);
            }
        } catch (IOException | RuntimeException failure) {
            for (int i = backups.size() - 1; i >= 0; i--) {
                BackupEntry entry = backups.get(i);
                try {
                    if (entry.existed()) {
                        Files.write(entry.target(), entry.originalContent());
                    } else {
                        Files.deleteIfExists(entry.target());
                    }
                } catch (IOException suppressed) {
                    failure.addSuppressed(suppressed);
                }
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            throw new IOException("component upgrade failed and was rolled back", failure);
        }
    }

    private static void replaceAtomicallyWithBackup(
            Path target,
            byte[] nextBytes,
            List<BackupEntry> backups)
            throws IOException {
        if (Files.isSymbolicLink(target) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("refusing non-regular managed target: " + target);
        }
        boolean existed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        byte[] backup = existed ? Files.readAllBytes(target) : null;
        Path nextFile = target.resolveSibling(target.getFileName() + ".next");
        Files.write(nextFile, nextBytes);
        Files.move(nextFile, target, StandardCopyOption.REPLACE_EXISTING);
        backups.add(new BackupEntry(target, backup, existed));
    }

    private static String normalizeMountRoot(String mountRoot) {
        if (mountRoot == null || mountRoot.isBlank()) {
            throw new IllegalArgumentException("mountRoot must not be blank");
        }
        String trimmed = mountRoot.trim();
        if ("/".equals(trimmed)) {
            return "";
        }
        String withoutTrailing = trimmed.endsWith("/") && trimmed.length() > 1
                ? trimmed.substring(0, trimmed.length() - 1)
                : trimmed;
        if (!withoutTrailing.matches("^(/[A-Za-z0-9._-]+)+$")) {
            throw new IllegalArgumentException("unsafe mountRoot: " + mountRoot);
        }
        for (String segment : withoutTrailing.substring(1).split("/")) {
            if (".".equals(segment) || "..".equals(segment)) {
                throw new IllegalArgumentException("unsafe mountRoot: " + mountRoot);
            }
        }
        return withoutTrailing;
    }

    private static String buildAtomicShellScript(
            String cleanRoot,
            GuestFeatureBundleExtractor.Bundle bundle,
            boolean includeGuestAgent) {
        StringBuilder sb = new StringBuilder();
        sb.append("#!/bin/busybox sh\n")
                .append("set -u\n")
                .append("BB=/bin/busybox\n")
                .append("BACKUP_DIR=\"/tmp/orchestella-upgrade-backup\"\n")
                .append("TARGET_ROOT=").append(cleanRoot.isEmpty() ? "'/'" : "'" + cleanRoot + "'").append("\n")
                .append("\"$BB\" rm -rf \"$BACKUP_DIR\" && \"$BB\" mkdir -p \"$BACKUP_DIR/usr/local/lib/orchestella\" ")
                .append("\"$BACKUP_DIR/etc/orchestella\" \"$BACKUP_DIR/var/lib/orchestella/provision\" ")
                .append("\"$BACKUP_DIR/usr/bin\"\n")
                .append("rollback_upgrade() {\n")
                .append("    step=\"$1\"\n")
                .append("    if [ -d \"$BACKUP_DIR\" ]; then\n")
                .append("        for f in \"$BACKUP_DIR/usr/local/lib/orchestella\"/*; do\n")
                .append("            [ -e \"$f\" ] && \"$BB\" cp -p \"$f\" \"").append(cleanRoot).append("/").append(FEATURE_DIR_REL).append("/\"\n")
                .append("        done\n")
                .append("        [ -e \"$BACKUP_DIR/etc/orchestella/feature-bundle-version\" ] && ")
                .append("\"$BB\" cp -p \"$BACKUP_DIR/etc/orchestella/feature-bundle-version\" \"").append(cleanRoot).append("/").append(BUNDLE_VERSION_REL).append("\"\n")
                .append("        [ -e \"$BACKUP_DIR/var/lib/orchestella/provision/state\" ] && ")
                .append("\"$BB\" cp -p \"$BACKUP_DIR/var/lib/orchestella/provision/state\" \"").append(cleanRoot).append("/").append(PROVISION_STATE_REL).append("\"\n")
                .append("        [ -e \"$BACKUP_DIR/usr/bin/orchestella-guest-agent\" ] && ")
                .append("\"$BB\" cp -p \"$BACKUP_DIR/usr/bin/orchestella-guest-agent\" \"").append(cleanRoot).append("/").append(GUEST_AGENT_REL).append("\"\n")
                .append("    fi\n")
                .append("    \"$BB\" printf 'ORCHESTELLA_UPGRADE_FAIL step=%s\\n' \"$step\"\n")
                .append("    exit 1\n")
                .append("}\n")
                .append("\"$BB\" mkdir -p \"").append(cleanRoot).append("/").append(FEATURE_DIR_REL).append("\" ")
                .append("\"").append(cleanRoot).append("/var/lib/orchestella/features\" ")
                .append("\"").append(cleanRoot).append("/etc/orchestella\" ")
                .append("\"").append(cleanRoot).append("/var/lib/orchestella/provision\" || rollback_upgrade mkdir\n")
                .append("\"$BB\" chmod 0700 \"").append(cleanRoot).append("/var/lib/orchestella/features\" || rollback_upgrade chmod_features_dir\n");

        for (GuestFeatureBundleExtractor.ExtractedFile file : bundle.files()) {
            String rel = FEATURE_DIR_REL + "/" + file.fileName();
            String mode = String.format(Locale.ROOT, "%04o", file.modeOctal());
            appendAtomicSwap(sb, cleanRoot, rel, STAGE_PREFIX + "/" + rel, mode);
        }
        appendAtomicSwap(sb, cleanRoot, BUNDLE_VERSION_REL, STAGE_PREFIX + "/" + BUNDLE_VERSION_REL, "0644");
        appendAtomicSwap(sb, cleanRoot, PROVISION_STATE_REL, STAGE_PREFIX + "/" + PROVISION_STATE_REL, "0644");
        if (includeGuestAgent) {
            appendAtomicSwap(sb, cleanRoot, GUEST_AGENT_REL, "/opt/droidlayer/guest-agent", "0755");
        }
        sb.append("\"$BB\" rm -rf \"$BACKUP_DIR\"\n")
                .append("\"$BB\" printf 'ORCHESTELLA_UPGRADE_OK bundle=%s\\n' '").append(bundle.bundleSha256()).append("'\n")
                .append("exit 0\n");
        return sb.toString();
    }

    private static void appendAtomicSwap(
            StringBuilder sb, String cleanRoot, String relPath, String stageSrc, String mode) {
        String dst = cleanRoot + "/" + relPath;
        String bak = "$BACKUP_DIR/" + relPath;
        sb.append("if [ -e \"").append(dst).append("\" ]; then \"$BB\" cp -p \"").append(dst)
                .append("\" \"").append(bak).append("\" || rollback_upgrade backup; fi\n")
                .append("\"$BB\" cp \"").append(stageSrc).append("\" \"").append(dst)
                .append(".next\" || rollback_upgrade stage\n")
                .append("\"$BB\" chmod ").append(mode).append(" \"").append(dst)
                .append(".next\" || rollback_upgrade chmod\n")
                .append("\"$BB\" mv \"").append(dst).append(".next\" \"").append(dst)
                .append("\" || rollback_upgrade swap\n");
    }
}
