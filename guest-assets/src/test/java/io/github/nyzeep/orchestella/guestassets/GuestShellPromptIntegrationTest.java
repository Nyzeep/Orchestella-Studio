package io.github.nyzeep.orchestella.guestassets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Runs the real-shell harness for the W03-01 prompt and OSC 133 hook.
 *
 * <p>{@code scripts/test-shell-prompt-integration.sh} drives {@code bash --norc -i} and
 * {@code sh} against the authoritative assets, which is the only way to prove PROMPT_COMMAND
 * coexistence, PS2 set-ness handling and exit-status propagation. A host without a POSIX bash
 * skips instead of failing: the agent-side grep contracts still run everywhere.
 */
final class GuestShellPromptIntegrationTest {

    private static Path getScriptsDir() {
        String projectDir = System.getProperty("guestAssetsProjectDir");
        if (projectDir != null && !projectDir.isBlank()) {
            return Path.of(projectDir).resolve("scripts");
        }
        return Path.of("scripts");
    }

    @Test
    void shellPromptIntegrationHarnessPasses() throws Exception {
        String bash = findPosixBash();
        Assumptions.assumeTrue(bash != null, "no POSIX bash on this host; harness skipped");

        Path harness = getScriptsDir().resolve("test-shell-prompt-integration.sh");
        assertTrue(Files.isRegularFile(harness), "harness must exist: " + harness);

        Process process = new ProcessBuilder(bash, harness.toString())
                .redirectErrorStream(true)
                .start();
        String output;
        try {
            output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
        int exit = process.exitValue();

        assertEquals(0, exit, "shell prompt harness failed:\n" + output);
        assertTrue(output.contains("SHELL_PROMPT_INTEGRATION_OK"),
                "harness did not report success:\n" + output);
        assertTrue(output.contains("0 failed"),
                "harness reported failed checks:\n" + output);
    }

    /**
     * Returns the first usable POSIX bash, or {@code null} when the host has none.
     *
     * <p>On Windows the inherited PATH also contains the WSL shim
     * ({@code system32\bash.exe}, {@code WindowsApps\bash.exe}), which is not a POSIX bash and may
     * be blocked outright. Those entries are skipped, and Git for Windows is located through
     * {@code git --exec-path} so the probe works without a hard-coded install directory.
     */
    private static String findPosixBash() {
        List<String> candidates = new java.util.ArrayList<>();
        String shell = System.getenv("SHELL");
        if (shell != null && !shell.isBlank()) {
            candidates.add(shell);
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String entry : path.split(java.io.File.pathSeparator)) {
                if (entry.isBlank() || isWslShim(entry)) {
                    continue;
                }
                candidates.add(Path.of(entry, "bash.exe").toString());
                candidates.add(Path.of(entry, "bash").toString());
            }
        }
        String gitRoot = gitInstallRoot();
        if (gitRoot != null) {
            candidates.add(Path.of(gitRoot, "bin", "bash.exe").toString());
            candidates.add(Path.of(gitRoot, "usr", "bin", "bash.exe").toString());
        }
        candidates.add("/bin/bash");
        for (String candidate : candidates) {
            if (canRunBash(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean isWslShim(String directory) {
        String normalized = directory.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        return normalized.endsWith("/system32") || normalized.contains("windowsapps");
    }

    /** Derives the Git for Windows installation root from {@code git --exec-path}. */
    private static String gitInstallRoot() {
        try {
            Process probe = new ProcessBuilder("git", "--exec-path")
                    .redirectErrorStream(true)
                    .start();
            String execPath = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .trim();
            if (!probe.waitFor(15, TimeUnit.SECONDS) || probe.exitValue() != 0 || execPath.isEmpty()) {
                return null;
            }
            // e.g. <git-root>/mingw64/libexec/git-core -> <git-root>
            Path core = Path.of(execPath);
            for (Path current = core; current != null; current = current.getParent()) {
                if (current.resolve("bin/bash.exe").toFile().isFile()
                        || current.resolve("bin/bash").toFile().isFile()) {
                    return current.toString();
                }
            }
            return null;
        } catch (IOException | IllegalArgumentException unavailable) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static boolean canRunBash(String candidate) {
        try {
            Process probe = new ProcessBuilder(candidate, "-c", "test -n \"$BASH_VERSION\"")
                    .redirectErrorStream(true)
                    .start();
            probe.getInputStream().readAllBytes();
            return probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0;
        } catch (IOException unavailable) {
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
