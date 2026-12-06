package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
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
    public void guestRefreshConvergesLegacySystemdVolumeWithoutRewritingOnRetry() throws Exception {
        Path root = newRoot();
        Path legacyStub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        Path bashrc = root.resolve("root/.bashrc");
        Files.writeString(legacyStub, LEGACY_TERMINAL_STUB);
        Files.writeString(bashrc, "alias gs='git status'\n");
        Path bundle = stageGuestRefresh("opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);

        assertEquals("UPDATED", runGuestRefresh(root, bundle));
        assertEquals(UmlGuestShellAssets.profileLoader(), Files.readString(legacyStub));
        assertEquals(
                UmlGuestShellAssets.profileGraphicsLoader(),
                Files.readString(root.resolve("etc/profile.d/10-orchestella-graphics.sh")));
        assertEquals(
                UmlGuestShellAssets.graphics(),
                Files.readString(root.resolve("etc/orchestella/shell/10-orchestella-graphics.sh")));
        assertEquals("alias gs='git status'\n", Files.readString(bashrc));
        Path stamp = root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE);
        assertEquals(UmlShellAssetUpgrader.stampBody(), Files.readString(stamp));

        FileTime old = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(legacyStub, old);
        Files.setLastModifiedTime(stamp, old);
        assertEquals("CURRENT", runGuestRefresh(root, bundle));
        assertEquals(old, Files.getLastModifiedTime(legacyStub));
        assertEquals(old, Files.getLastModifiedTime(stamp));
    }

    @Test
    public void guestRefreshPreservesAnEditedStubAndStopsAllWritesWhenDisabled() throws Exception {
        Path root = newRoot();
        Path stub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        Path shellDir = Files.createDirectories(root.resolve("etc/orchestella/shell"));
        Path disabled = Files.createFile(shellDir.resolve(UmlGuestShellAssets.DISABLE_MARKER));
        String custom = LEGACY_TERMINAL_STUB + "export USER_FLAG=1\n";
        Files.writeString(stub, custom);
        Path bundle = stageGuestRefresh("opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);

        assertEquals("DISABLED", runGuestRefresh(root, bundle));
        assertFalse(Files.exists(shellDir.resolve(UmlGuestShellAssets.STAMP_FILE)));
        assertFalse(Files.exists(root.resolve("etc/profile.d/00-orchestella-env.sh")));
        assertEquals(custom, Files.readString(stub));

        Files.delete(disabled);
        assertEquals("USER_MODIFIED", runGuestRefresh(root, bundle));
        assertEquals(custom, Files.readString(stub));
        assertEquals(UmlGuestShellAssets.prompt(),
                Files.readString(shellDir.resolve(UmlGuestShellAssets.PROMPT_FILE)));
    }

    @Test
    public void guestRefreshRefusesSymlinkedAncestorBeforeWriting() throws Exception {
        Path root = newRoot();
        Path external = temp.newFolder("external-orchestella").toPath();
        Path ancestor = root.resolve("etc/orchestella");
        Files.delete(ancestor);
        try {
            Files.createSymbolicLink(ancestor, external);
        } catch (IOException | UnsupportedOperationException unavailable) {
            Assume.assumeNoException(unavailable);
        }
        Path bundle = stageGuestRefresh("opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);

        assertEquals("USER_MODIFIED", runGuestRefresh(root, bundle));
        assertFalse(Files.exists(external.resolve("shell")));
        assertFalse(Files.exists(root.resolve("etc/profile.d/00-orchestella-env.sh")));
    }

    @Test
    public void guestRefreshRejectsIncompletePayloadBeforeChangingOriginalDisk() throws Exception {
        Path root = newRoot();
        Path stub = root.resolve("etc/profile.d/20-orchestella-terminal-integration.sh");
        Files.writeString(stub, LEGACY_TERMINAL_STUB);
        Path bundle = stageGuestRefresh("opensuse", UmlDistroCapabilityCatalog.KernelProfile.FULL_SMP_ARM64);
        Files.writeString(bundle.resolve("etc/profile.d/20-orchestella-terminal-integration.sh"), "truncated\n");

        assertEquals("shell-refresh-bundle", runGuestRefresh(root, bundle, 1));
        assertEquals(LEGACY_TERMINAL_STUB, Files.readString(stub));
        assertFalse(Files.exists(root.resolve("etc/orchestella/shell")));
    }

    @Test
    public void alpineGuestRefreshReplacesOnlyItsRecognizedRcAndShellAssets() throws Exception {
        Path root = newRoot();
        Path ashrc = root.resolve("etc/orchestella/ashrc");
        Files.writeString(ashrc, """
                # Orchestella interactive Alpine shell readiness (no OSC 133;A block mode; BusyBox ash lacks PS0/DEBUG)
                case "$-" in
                    *i*)
                        PS1='\\u@\\h:\\w\\$ '
                        printf '\\033]133;B;orchestella=prompt\\007'
                        ;;
                esac
                """);
        Path bundle = stageGuestRefresh("alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64);

        assertEquals("UPDATED", runGuestRefresh(root, bundle));
        assertEquals(UmlGuestShellAssets.alpineRc(), Files.readString(ashrc));
        String stamp = UmlShellAssetUpgrader.stampBody(UmlDistroCapabilityCatalog.resolveRuntimeProfile(
                "alpine", UmlDistroCapabilityCatalog.KernelProfile.FAST_UP_ARM64));
        assertEquals(stamp, Files.readString(root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE)));
        assertTrue(stamp.contains("\netc/orchestella/ashrc="));
        assertFalse(Files.exists(root.resolve("etc/profile.d/00-orchestella-env.sh")));
        assertEquals("CURRENT", runGuestRefresh(root, bundle));
    }

    private Path stageGuestRefresh(String distroId, UmlDistroCapabilityCatalog.KernelProfile profile)
            throws IOException {
        Path bundle = temp.newFolder("guest-refresh").toPath();
        UmlShellAssetUpgrader.stageGuestRefresh(bundle,
                UmlDistroCapabilityCatalog.resolveRuntimeProfile(distroId, profile));
        return bundle;
    }

    private String runGuestRefresh(Path root, Path bundle) throws Exception {
        return runGuestRefresh(root, bundle, 0);
    }

    private String runGuestRefresh(Path root, Path bundle, int expectedExit) throws Exception {
        Path shell = findPosixShell();
        Assume.assumeTrue("A POSIX shell is required for the guest refresh test", shell != null);
        Path dispatcher = Files.createTempFile(temp.getRoot().toPath(), "applets-", ".sh");
        Files.writeString(dispatcher, "#!/bin/sh\nexec \"$@\"\n");
        dispatcher.toFile().setExecutable(true);
        Process process = new ProcessBuilder(shell.toString(), shellPath(bundle.resolve("refresh.sh")),
                shellPath(root), shellPath(bundle), shellPath(dispatcher))
                .redirectErrorStream(true)
                .start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("Guest shell refresh did not exit");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, expectedExit, process.exitValue());
        return output.trim();
    }

    private static String shellPath(Path path) {
        return path.toAbsolutePath().toString().replace('\\', '/');
    }

    private static Path findPosixShell() throws Exception {
        Path sh = Path.of("/bin/sh");
        if (Files.isExecutable(sh)) {
            return sh;
        }
        Process git;
        try {
            git = new ProcessBuilder("git", "--exec-path").redirectErrorStream(true).start();
        } catch (IOException unavailable) {
            return null;
        }
        if (!git.waitFor(5, TimeUnit.SECONDS)) {
            git.destroyForcibly();
            return null;
        }
        if (git.exitValue() != 0) {
            return null;
        }
        String output = new String(git.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        for (Path dir = Path.of(output); dir != null; dir = dir.getParent()) {
            Path bash = dir.resolve("bin/bash.exe");
            if (Files.isRegularFile(bash)) {
                return bash;
            }
        }
        return null;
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
        assertEquals(
                UmlGuestShellAssets.profileGraphicsLoader(),
                Files.readString(
                        root.resolve("etc/profile.d/10-orchestella-graphics.sh"),
                        StandardCharsets.UTF_8));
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
        Path stamp = root.resolve("etc/orchestella/shell/" + UmlGuestShellAssets.STAMP_FILE);
        FileTime old = FileTime.fromMillis(1_600_000_000_000L);
        Files.setLastModifiedTime(stamp, old);

        UmlShellAssetUpgrader.RefreshResult second = UmlShellAssetUpgrader.applyToMountedRoot(root);

        assertTrue("a converged volume must not be rewritten", second.isNoOp());
        assertTrue(second.refreshed().isEmpty());
        assertTrue(second.skippedUserModified().isEmpty());
        assertEquals(old, Files.getLastModifiedTime(stamp));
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
                "etc/orchestella/shell/10-orchestella-graphics.sh",
                "etc/orchestella/shell/20-orchestella-terminal-integration.sh",
                "etc/orchestella/shell/aliases.sh",
                "etc/profile.d/00-orchestella-env.sh",
                "etc/profile.d/10-orchestella-graphics.sh",
                "etc/profile.d/20-orchestella-terminal-integration.sh")) {
            assertTrue("stamp must record " + relative, stamp.contains("\n" + relative + "=")
                    || stamp.startsWith(relative + "="));
        }
        assertTrue("stamp must carry the bundle version", stamp.startsWith("version="));
        assertEquals("every managed path must appear exactly once",
                8, stamp.lines().filter(line -> line.contains("=") && !line.startsWith("version=")).count());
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
