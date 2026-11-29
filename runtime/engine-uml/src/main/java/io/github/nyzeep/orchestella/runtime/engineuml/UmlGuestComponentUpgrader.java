package io.github.nyzeep.orchestella.runtime.engineuml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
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

    private UmlGuestComponentUpgrader() {}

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
