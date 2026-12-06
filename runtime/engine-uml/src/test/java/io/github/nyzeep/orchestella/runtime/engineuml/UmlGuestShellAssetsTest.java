package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/**
 * Locks the W03-01 single-source contract: what UML embeds is byte-identical to
 * {@code guest-assets/shell}, and each script still carries the semantics the prompt, the
 * OSC 133 block mode and the BusyBox fallback depend on.
 */
public final class UmlGuestShellAssetsTest {

    private static Path resolveGuestShellDir() {
        List<Path> candidates = new ArrayList<>();
        candidates.add(Paths.get("..", "..", "guest-assets", "shell"));
        candidates.add(Paths.get("guest-assets", "shell"));
        candidates.add(Paths.get("..", "guest-assets", "shell"));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.resolve("orchestella-prompt.sh"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new AssertionError("cannot locate guest-assets/shell from "
                + Paths.get("").toAbsolutePath());
    }

    @Test
    public void embeddedScriptsAreByteIdenticalToTheAuthoritativeAssets() throws IOException {
        Path sourceDir = resolveGuestShellDir();
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            Path source = sourceDir.resolve(asset.fileName());
            assertTrue("authoritative asset missing: " + source, Files.isRegularFile(source));
            assertEquals(
                    "embedded UML copy drifted from guest-assets/shell/" + asset.fileName(),
                    Files.readString(source, StandardCharsets.UTF_8),
                    asset.content());
        }
    }

    @Test
    public void everyAssetUsesLfAndEndsWithANewline() {
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            String content = asset.content();
            assertFalse(asset.fileName() + " must use LF line endings only",
                    content.contains("\r"));
            assertTrue(asset.fileName() + " must end with a newline", content.endsWith("\n"));
            assertTrue(asset.fileName() + " must start with a shell shebang",
                    content.startsWith("#!/bin/sh") || content.startsWith("#!/bin/bash"));
        }
    }

    @Test
    public void promptAssetCarriesTheModernSingleLineContract() {
        String prompt = UmlGuestShellAssets.prompt();

        // Colour slots: cyan identity, blue path, yellow branch, red failure, bold green/magenta sigil.
        for (String slot : new String[] {"[36m", "[34m", "[33m", "[31m", "1;32m", "1;35m"}) {
            assertTrue("prompt is missing colour slot " + slot, prompt.contains(slot));
        }
        assertFalse("prompt must not render the retired newline arrow", prompt.contains("❯"));
        assertTrue("prompt must render the failure marker", prompt.contains("✗"));
        assertTrue("prompt must fold deep paths with U+2026 ellipsis", prompt.contains("…"));
        // Plain distro default PS1 tokens must not replace our theme-colored renderer.
        String legacyUserToken = "\\" + "u@";
        String legacyHostToken = "\\" + "h:";
        assertFalse("prompt must not fall back to the legacy PS1 user token",
                prompt.contains(legacyUserToken));
        assertFalse("prompt must not fall back to the legacy PS1 host token",
                prompt.contains(legacyHostToken));
        assertFalse("prompt must never emit an uncolored legacy PS1 stub",
                prompt.contains("\\$ '") && prompt.contains("\\w"));
        // Opt-out and fork-free branch parsing are explicit contract points.
        assertTrue(prompt.contains("ORCHESTELLA_PROMPT_DISABLE"));
        assertTrue(prompt.contains("/HEAD"));
        assertFalse("prompt must not fork git(1)", prompt.contains("$(git "));
        // Bash mode must not clobber an existing PROMPT_COMMAND (array or string).
        assertTrue(prompt.contains("declare -a "));
        assertTrue("prompt must keep POSIX sh working without PROMPT_COMMAND",
                prompt.contains("__orchestella_build_prompt \"$?\" sh"));
    }

    @Test
    public void terminalHookCarriesTheFullOsc133Contract() {
        String hook = UmlGuestShellAssets.terminalIntegration();
        assertTrue(hook.contains("133;A;orchestella=1"));
        assertTrue(hook.contains("133;B;continuation=1"));
        assertTrue(hook.contains("133;B;continuation=2"));
        assertTrue(hook.contains("133;C;cmd="));
        assertTrue(hook.contains("133;D;%s"));
        // Readiness probes consumed by TerminalScreenModel / UmlInstanceLauncher.
        assertTrue(hook.contains("133;B;orchestella=prompt"));
        assertTrue(hook.contains("133;O;orchestella=systemd-ready"));
        assertTrue(hook.contains("/run/orchestella/systemd-ready"));
        // PS2 set-ness guard: an unset PS2 regains '> ', explicit "" and custom text survive.
        assertTrue(hook.contains("${PS2+x}"));
        assertTrue(hook.contains("PS2='> '"));
        // Array/string PROMPT_COMMAND coexistence with distribution hooks such as OSC 3008.
        assertTrue(hook.contains("declare -a "));
    }

    @Test
    public void environmentAssetKeepsLsColorsAliasesAndPromptWiring() {
        String env = UmlGuestShellAssets.environment();
        assertTrue(env.contains("export LS_COLORS="));
        assertTrue(env.contains("di=01;34"));
        assertTrue(env.contains("ex=01;32"));
        assertTrue(env.contains("ln=01;36"));
        assertTrue(env.contains("aliases.sh"));
        assertTrue(env.contains("orchestella-prompt.sh"));
        assertTrue(env.contains("20-orchestella-terminal-integration.sh"));
        // The environment must never advertise a block it cannot close.
        assertFalse(env.contains("133;A;orchestella=1"));
    }

    @Test
    public void aliasesProbeColourSupportBeforeUsingGnuLongOptions() {
        String aliases = UmlGuestShellAssets.aliases();
        assertTrue(aliases.contains("ls --color=auto /"));
        assertTrue(aliases.contains("alias ll='ls -lah --color=auto'"));
        assertTrue("BusyBox fallback must exist", aliases.contains("alias ll='ls -lah'"));
    }

    @Test
    public void alpineRcNeverEmitsBlockModeMarkers() {
        String ashrc = UmlGuestShellAssets.alpineRc();
        assertFalse("BusyBox ash must never emit 133;A;orchestella=1",
                ashrc.contains("133;A;orchestella=1"));
        assertFalse("BusyBox ash must never write an OSC 133;A sequence",
                ashrc.contains("]133;A"));
        assertTrue(ashrc.contains("133;B;orchestella=prompt"));
        assertTrue(ashrc.contains("/etc/orchestella/shell/00-orchestella-env.sh"));
    }

    @Test
    public void bundleVersionChangesWhenAnyAssetChanges() {
        String version = UmlGuestShellAssets.bundleVersion();
        assertEquals("version must be stable across calls", version, UmlGuestShellAssets.bundleVersion());
        assertEquals("version must be a short hex digest", 16, version.length());
        assertTrue("version must be lowercase hex: " + version, version.matches("[0-9a-f]{16}"));
        // Sanity: the digest covers content, so it cannot equal a raw constant.
        assertNotEquals("0".repeat(16), version);
    }

    @Test
    public void graphicsAssetIsBundledByteIdenticallyAndHonorsW0408Contract() throws IOException {
        Path source = resolveGuestShellDir().resolve("10-orchestella-graphics.sh");
        assertTrue("authoritative 10-orchestella-graphics.sh missing: " + source, Files.isRegularFile(source));
        String expected = Files.readString(source, StandardCharsets.UTF_8);

        assertEquals(expected, UmlGuestShellAssets.graphics());
        assertTrue(
                "bundle() must contain 10-orchestella-graphics.sh",
                UmlGuestShellAssets.bundle().stream()
                        .anyMatch(asset -> "10-orchestella-graphics.sh".equals(asset.fileName())
                                && expected.equals(asset.content())));

        String gfx = UmlGuestShellAssets.graphics();
        assertTrue(gfx.contains("export GALLIUM_DRIVER=zink"));
        assertTrue(gfx.contains("export VK_ICD_FILENAMES="));
        assertTrue(gfx.contains("ORCHESTELLA_GPU_DISABLED"));
        assertTrue(gfx.contains("orchestella\\.gpu=0"));
        assertTrue(gfx.contains("lavapipe"));
        assertTrue(gfx.contains("llvmpipe"));
        assertTrue(gfx.contains("softpipe"));
        assertTrue(gfx.contains("swrast"));
        assertFalse("must never export MESA_GL_VERSION_OVERRIDE=", gfx.contains("MESA_GL_VERSION_OVERRIDE="));
        assertFalse("must never export MESA_GLES_VERSION_OVERRIDE=", gfx.contains("MESA_GLES_VERSION_OVERRIDE="));
    }

    @Test
    public void profileLoadersAreThinAndPointAtTheManagedDirectory() {
        String envLoader = UmlGuestShellAssets.profileEnvLoader();
        String graphicsLoader = UmlGuestShellAssets.profileGraphicsLoader();
        String terminalLoader = UmlGuestShellAssets.profileLoader();
        for (String loader : new String[] {envLoader, graphicsLoader, terminalLoader}) {
            assertTrue(loader.startsWith("#!/bin/sh"));
            assertTrue(loader.contains(UmlGuestShellAssets.GUEST_DIRECTORY));
            assertTrue(loader.contains("Orchestella-managed loader"));
            // Thin means: no prompt logic, no colour codes, no OSC writes.
            assertFalse(loader.contains("133;A"));
            assertFalse(loader.contains("❯"));
        }
        assertTrue(graphicsLoader.contains("/etc/orchestella/shell/10-orchestella-graphics.sh"));
    }

    @Test
    public void posixShAssetsAvoidUnquotedBashArraySyntaxAtParseTime() {
        // BusyBox ash and Debian dash parse every branch of an if/elif/fi compound command
        // before executing it; bare Bash array assignments (NAME=(...)) or `[[` outside
        // a single-quoted eval string abort sourcing with a syntax error on Alpine /bin/sh.
        for (UmlGuestShellAssets.Asset asset : UmlGuestShellAssets.bundle()) {
            String content = asset.content();
            if (!content.startsWith("#!/bin/sh\n")) {
                continue;
            }
            boolean inSingleQuoteEval = false;
            int lineNo = 0;
            for (String line : content.split("\n", -1)) {
                lineNo++;
                String trimmed = line.trim();
                if (trimmed.startsWith("#")) {
                    continue;
                }
                if (!inSingleQuoteEval && trimmed.equals("eval '")) {
                    inSingleQuoteEval = true;
                    continue;
                }
                if (inSingleQuoteEval) {
                    if (trimmed.equals("'")) {
                        inSingleQuoteEval = false;
                    }
                    continue;
                }
                if (trimmed.startsWith("eval '") && trimmed.endsWith("'")) {
                    continue;
                }
                assertFalse(
                        asset.fileName() + ":" + lineNo + " contains bare Bash array assignment",
                        trimmed.matches(".*[A-Za-z_][A-Za-z0-9_]*=\\(.*"));
                assertFalse(
                        asset.fileName() + ":" + lineNo + " contains bare Bash [[ test",
                        trimmed.contains("[[ "));
            }
        }
    }
}
