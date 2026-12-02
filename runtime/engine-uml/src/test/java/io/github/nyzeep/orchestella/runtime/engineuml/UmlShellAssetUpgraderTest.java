package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * W03-01 old-volume refresh: a root assembled before the modern prompt existed must gain the
 * bundle without ever overwriting a user-authored file, and repeated refreshes must be no-ops.
 */
public final class UmlShellAssetUpgraderTest {

    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    /**
     * Frozen W01/W02 fixture: the exact bytes the previous provisioning build wrote to
     * {@code /etc/profile.d/20-orchestella-terminal-integration.sh}. The upgrader recognises this
     * whole-file hash (never a banner line) before replacing it, so this constant is what makes
     * "old volume gets the modern hook" testable without a device.
     */
    private static final String LEGACY_TERMINAL_STUB = """
            # Orchestella interactive Debian shell readiness marker
            case "$-" in
                *i*)
                    if [ -n "${BASH_VERSION:-}" ]; then
                        _orchestella_prompt_emit() {
                            if [ "${_ORCHESTELLA_SYSTEMD_OSC_SENT:-0}" != 1 ] && [ -r /run/orchestella/systemd-ready ]; then
                                _ORCHESTELLA_SYSTEMD_OSC_SENT=1
                                printf '\\033]133;O;orchestella=systemd-ready\\007'
                            fi
                            printf '\\033]133;B;orchestella=prompt\\007'
                        }
                        case ";${PROMPT_COMMAND:-};" in
                            *";_orchestella_prompt_emit;"*) ;;
                            *)
                                if [ -n "${PROMPT_COMMAND:-}" ]; then
                                    PROMPT_COMMAND="${PROMPT_COMMAND};_orchestella_prompt_emit"
                                else
                                    PROMPT_COMMAND="_orchestella_prompt_emit"
                                fi
                                ;;
                        esac
                    else
                        PS1='\\u@\\h:\\w\\$ '
                        if [ "${_ORCHESTELLA_SYSTEMD_OSC_SENT:-0}" != 1 ] && [ -r /run/orchestella/systemd-ready ]; then
                            _ORCHESTELLA_SYSTEMD_OSC_SENT=1
                            printf '\\033]133;O;orchestella=systemd-ready\\007'
                        fi
                        printf '\\033]133;B;orchestella=prompt\\007'
                    fi
                    ;;
            esac
            """;

    private Path newRoot() throws IOException {
        Path root = temp.newFolder("mounted-root").toPath();
        Files.createDirectories(root.resolve("etc/profile.d"));
        Files.createDirectories(root.resolve("etc/orchestella"));
        Files.createDirectories(root.resolve("home/dev"));
        Files.createDirectories(root.resolve("root"));
        return root;
    }

    @Test
    public void refreshesLegacyStubAndInstallsTheBundle() throws IOException {
        Path root = newRoot();
        Path legacyStub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        Files.writeString(legacyStub, LEGACY_TERMINAL_STUB, StandardCharsets.UTF_8);
        // A user-owned dotfile that must survive untouched.
        Path bashrc = root.resolve("root/.bashrc");
        Files.writeString(bashrc, "alias gs='git status'\n", StandardCharsets.UTF_8);

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertFalse("legacy stub must be replaced", result.isNoOp());
        assertTrue(result.refreshed().contains("etc/profile.d/20-orchestella-terminal-integration.sh"));
        assertEquals(
                UmlGuestShellAssets.profileLoader(),
                Files.readString(legacyStub, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(
                root.resolve("etc/profile.d/00-orchestella-env.sh")));
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            Path installed = root.resolve("etc/orchestella/shell/" + asset.fileName());
            assertTrue("bundle asset must be installed: " + installed, Files.isRegularFile(installed));
            assertEquals(asset.content(), Files.readString(installed, StandardCharsets.UTF_8));
        }
        assertEquals("user .bashrc must be byte-identical",
                "alias gs='git status'\n", Files.readString(bashrc, StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(
                root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE)));
    }

    @Test
    public void secondRefreshIsANoOp() throws IOException {
        Path root = newRoot();
        UmlShellAssetUpgrader.applyToMountedRoot(root);

        UmlShellAssetUpgrader.RefreshResult second = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue("a converged volume must not be rewritten", second.isNoOp());
        assertTrue(second.refreshed().isEmpty());
        assertTrue(second.skippedUserModified().isEmpty());
    }

    @Test
    public void userEditedBundleFileIsPreserved() throws IOException {
        Path root = newRoot();
        UmlShellAssetUpgrader.applyToMountedRoot(root);
        Path prompt = root.resolve("etc/orchestella/shell/orchestella-prompt.sh");
        String custom = "# my own prompt\nPS1='me> '\n";
        Files.writeString(prompt, custom, StandardCharsets.UTF_8);

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertEquals(custom, Files.readString(prompt, StandardCharsets.UTF_8));
        assertTrue(result.skippedUserModified().contains("etc/orchestella/shell/orchestella-prompt.sh"));
        // Everything else still converges.
        assertTrue(result.unchanged().contains("etc/orchestella/shell/00-orchestella-env.sh"));
    }

    @Test
    public void userModifiedLegacyStubWithoutFingerprintIsNotOverwritten() throws IOException {
        Path root = newRoot();
        Path stub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        String userOwned = "# hand written by the user\nexport MY_FLAG=1\n";
        Files.writeString(stub, userOwned, StandardCharsets.UTF_8);

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertEquals(userOwned, Files.readString(stub, StandardCharsets.UTF_8));
        assertTrue(result.skippedUserModified()
                .contains("etc/profile.d/20-orchestella-terminal-integration.sh"));
    }

    @Test
    public void disableMarkerStopsEveryWrite() throws IOException {
        Path root = newRoot();
        Path shellDir = Files.createDirectories(root.resolve("etc/orchestella/shell"));
        Files.writeString(
                shellDir.resolve(UmlGuestShellAssets.DISABLE_MARKER), "", StandardCharsets.UTF_8);
        Path stub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        Files.writeString(stub, LEGACY_TERMINAL_STUB, StandardCharsets.UTF_8);

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue("the user asked Orchestella to stay out", result.skippedByUserFlag());
        assertTrue(result.refreshed().isEmpty());
        assertEquals(LEGACY_TERMINAL_STUB, Files.readString(stub, StandardCharsets.UTF_8));
        assertFalse(Files.exists(shellDir.resolve(UmlGuestShellAssets.PROMPT_FILE)));
    }

    @Test
    public void symlinkedManagedTargetIsTreatedAsUserOwned() throws IOException {
        Path root = newRoot();
        Path shellDir = Files.createDirectories(root.resolve("etc/orchestella/shell"));
        Path external = temp.newFile("outside-prompt.sh").toPath();
        Files.writeString(external, "# outside\n", StandardCharsets.UTF_8);
        try {
            Files.createSymbolicLink(
                    shellDir.resolve(UmlGuestShellAssets.PROMPT_FILE), external);
        } catch (IOException | UnsupportedOperationException unavailable) {
            return; // No symlink support on this host: the guard is exercised elsewhere.
        }

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue(result.skippedUserModified()
                .contains("etc/orchestella/shell/" + UmlGuestShellAssets.PROMPT_FILE));
        assertEquals("# outside\n", Files.readString(external, StandardCharsets.UTF_8));
    }

    @Test
    public void symlinkedManagedDirectoryIsTreatedAsUserOwned() throws IOException {
        Path root = newRoot();
        Path outside = Files.createDirectories(temp.newFolder("outside-shell").toPath());
        try {
            Files.createSymbolicLink(root.resolve("etc/orchestella/shell"), outside);
        } catch (IOException | UnsupportedOperationException unavailable) {
            return; // No symlink support on this host.
        }

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue(result.skippedUserModified().contains("etc/orchestella/shell"));
        try (java.util.stream.Stream<Path> written = Files.list(outside)) {
            assertTrue("nothing may be written through a symlinked managed directory",
                    written.findAny().isEmpty());
        }
    }

    @Test
    public void installedBundleFileIsRefreshedWhenTheBuildMovesOn() throws Exception {
        Path root = newRoot();
        UmlShellAssetUpgrader.applyToMountedRoot(root);
        Path prompt = root.resolve("etc/orchestella/shell/orchestella-prompt.sh");
        Path stamp = root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE);

        // Simulate the volume carrying the previous build's prompt: the file says "old", and the
        // stamp records that exact hash, which is how Orchestella knows it installed it.
        String previous = "# previous Orchestella prompt revision\nPS1='old> '\n";
        Files.writeString(prompt, previous, StandardCharsets.UTF_8);
        String previousHash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256")
                        .digest(previous.getBytes(StandardCharsets.UTF_8)));
        String rewritten = Files.readString(stamp, StandardCharsets.UTF_8).replaceFirst(
                "(?m)^etc/orchestella/shell/orchestella-prompt\\.sh=.*$",
                "etc/orchestella/shell/orchestella-prompt.sh=" + previousHash);
        Files.writeString(stamp, rewritten, StandardCharsets.UTF_8);

        UmlShellAssetUpgrader.RefreshResult result = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue("a newer bundle must replace the previous revision",
                result.refreshed().contains("etc/orchestella/shell/orchestella-prompt.sh"));
        assertEquals(UmlGuestShellAssets.prompt(), Files.readString(prompt, StandardCharsets.UTF_8));
    }

    @Test
    public void stampRecordsEveryManagedPathWithADistinctKey() throws IOException {
        Path root = newRoot();
        UmlShellAssetUpgrader.applyToMountedRoot(root);
        String stamp = Files.readString(
                root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE),
                StandardCharsets.UTF_8);

        // A key collision here would silently make a later refresh skip the colliding asset.
        for (String relative : List.of(
                "etc/orchestella/shell/orchestella-prompt.sh",
                "etc/orchestella/shell/00-orchestella-env.sh",
                "etc/orchestella/shell/20-orchestella-terminal-integration.sh",
                "etc/orchestella/shell/aliases.sh",
                "etc/profile.d/00-orchestella-env.sh",
                "etc/profile.d/20-orchestella-terminal-integration.sh")) {
            assertTrue("stamp must record " + relative, stamp.contains("\n" + relative + "=")
                    || stamp.startsWith(relative + "="));
        }
        assertTrue("stamp must carry the bundle version", stamp.startsWith("version="));
        assertEquals("every managed path must appear exactly once",
                6, stamp.lines().filter(line -> line.contains("=") && !line.startsWith("version=")).count());
    }

    @Test
    public void missingRootFailsClosed() {
        try {
            UmlShellAssetUpgrader.applyToMountedRoot(temp.getRoot().toPath().resolve("absent"));
            throw new AssertionError("expected IOException for a missing root");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("does not exist"));
        }
    }

    @Test
    public void neverWritesOutsideTheManagedSet() throws IOException {
        Path root = newRoot();
        List<String> sentinels = List.of(
                "root/.profile", "root/.bash_profile", "home/dev/.bashrc", "etc/passwd");
        for (String relative : sentinels) {
            Path path = root.resolve(relative);
            Files.createDirectories(path.getParent());
            Files.writeString(path, "sentinel:" + relative + "\n", StandardCharsets.UTF_8);
        }

        UmlShellAssetUpgrader.applyToMountedRoot(root);

        for (String relative : sentinels) {
            assertEquals("unmanaged path was modified: " + relative,
                    "sentinel:" + relative + "\n",
                    Files.readString(root.resolve(relative), StandardCharsets.UTF_8));
        }
    }
}
