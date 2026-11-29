package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public class GuestFeatureBundleExtractorTest {

    @Test
    public void extractsAllCanonicalFeatureFilesFromPackagedGuestInit() throws Exception {
        Path guestInit = Path.of("..", "..", "app", "src", "main", "resources", "guest_init");
        if (!Files.isRegularFile(guestInit)) {
            guestInit = Path.of("app", "src", "main", "resources", "guest_init");
        }
        assertTrue("expected packaged guest_init at " + guestInit.toAbsolutePath(), Files.isRegularFile(guestInit));

        GuestFeatureBundleExtractor.Bundle bundle;
        try (InputStream in = Files.newInputStream(guestInit)) {
            bundle = GuestFeatureBundleExtractor.extract(in);
        }

        assertEquals(GuestFeatureBundleExtractor.REQUIRED_FILES, bundle.byName().keySet());
        assertEquals(64, bundle.bundleSha256().length());

        GuestFeatureBundleExtractor.ExtractedFile profilectl = bundle.byName().get("profilectl");
        assertEquals(0755, profilectl.modeOctal());
        String profilectlText = new String(profilectl.content(), StandardCharsets.UTF_8);
        assertTrue(profilectlText.contains("docker-engine"));
        assertFalse(profilectlText.contains("\r\n"));

        GuestFeatureBundleExtractor.ExtractedFile inputs = bundle.byName().get("inputs.json");
        assertEquals(0644, inputs.modeOctal());
        String inputsText = new String(inputs.content(), StandardCharsets.UTF_8);
        assertTrue(inputsText.contains("\"docker_engine\""));

        GuestFeatureBundleExtractor.ExtractedFile profilectlPy = bundle.byName().get("profilectl.py");
        assertEquals(0755, profilectlPy.modeOctal());
        String profilectlPyText = new String(profilectlPy.content(), StandardCharsets.UTF_8);
        assertTrue(profilectlPyText.contains("orchestella-guest-agent.service"));
        assertTrue(profilectlPyText.contains("self.installed_packages()"));
    }

    @Test
    public void failsClosedWhenRequiredFileOrMarkerIsMissing() {
        String truncated = """
                install_guest_optional_features() {
                    mkdir -p "$1/usr/local/lib/orchestella" || return 1
                    cat > "$1/usr/local/lib/orchestella/profilectl.next" <<'ORCHESTELLA_FEATURE_AAAABBBB' || return 1
                #!/bin/sh
                ORCHESTELLA_FEATURE_AAAABBBB
                    chmod 0755 "$1/usr/local/lib/orchestella/profilectl.next" || return 1
                    mv "$1/usr/local/lib/orchestella/profilectl.next" "$1/usr/local/lib/orchestella/profilectl" || return 1
                }
                """;
        IOException error = assertThrows(
                IOException.class,
                () -> GuestFeatureBundleExtractor.extractUtf8(truncated));
        assertTrue(error.getMessage().contains("missing required feature file"));
    }

    @Test
    public void failsClosedOnUnterminatedHeredoc() {
        String unterminated = """
                install_guest_optional_features() {
                    mkdir -p "$1/usr/local/lib/orchestella" || return 1
                    cat > "$1/usr/local/lib/orchestella/profilectl.next" <<'ORCHESTELLA_FEATURE_AAAABBBB' || return 1
                #!/bin/sh
                }
                """;
        IOException error = assertThrows(
                IOException.class,
                () -> GuestFeatureBundleExtractor.extractUtf8(unterminated));
        assertTrue(error.getMessage().contains("unterminated feature heredoc"));
    }
}
