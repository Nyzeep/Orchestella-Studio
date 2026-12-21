package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Ticket 10 executable guards. They are intentionally source-level where the
 * invariant is "this dependency/class must not exist"; Gradle's module graph
 * cannot express a negative dependency, and a deleted class must not come back
 * through a convenience import.
 */
public final class IntegrationGuardsTest {

    @Test
    public void avfEngineHasNoQemuEngineDependency() throws IOException {
        Path engine = repoRoot().resolve("runtime/engine-avf/src/main/java");
        try (Stream<Path> files = Files.walk(engine)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                assertFalse("AVF engine must not import QEMU engine types: " + file,
                        source.contains("import io.github.nyzeep.orchestella.runtime.engineqemu."));
            }
        }
    }

    @Test
    public void deletedDisplayAndForwardingChannelsStayOutOfProduction() {
        for (String missing : List.of(
                "AvfWaylandChannel.java",
                "AvfGraphicsVsockProtocol.java",
                "AvfAudioChannel.java",
                "AvfAudioVsockProtocol.java",
                "AvfVsockPortForwarder.java",
                "QemuWaylandChannel.java",
                "ui/screens/wizard/WizardScreen.kt",
                "ui/screens/wizard/WizardStepContents.kt",
                "SetupWizardActivity.java",
                "SetupWizardActivity.kt")) {
            assertFalse(missing + " is a dead path and must not return",
                    Files.exists(repoRoot().resolve("app/src/main/java/io/github/nyzeep/orchestella")
                            .resolve(missing)));
        }
    }

    @Test
    public void avfSingleVcpuConstraintIsVisibleBeforeLaunch() throws IOException {
        String projection = read(
                "app/src/main/java/io/github/nyzeep/orchestella/ui/screens/wizard/WizardUiState.kt");
        assertTrue("the wizard must ask the admission layer",
                projection.contains("AvfLaunchAdmission.cpuSupport"));
        assertTrue("the wizard must branch on the single-vCPU refusal",
                projection.contains("NEEDS_SINGLE_VCPU"));

        String bridge = read(
                "app/src/main/java/io/github/nyzeep/orchestella/flutterbridge/InstallWizardProjection.kt");
        assertTrue("the installer must project the dedicated AVF notice",
                bridge.contains("\"cpuNotice\" to when")
                        && bridge.contains("hw.cpuAvfNotice -> context.getString(R.string.wizard_config_vcpu_avf_notice)"));
        String installer = read("orchestella_flutter/lib/ui/features/distros/install_wizard_screen.dart");
        assertTrue("the Flutter wizard must render the CPU notice",
                installer.contains("_note(_text('cpuNotice'))"));

        String strings = read("app/src/main/res/values/strings.xml");
        assertTrue("the notice must state the 1 vCPU constraint in user terms",
                strings.contains("仅支持 1 vCPU"));
        assertTrue("the notice must explain the QEMU fallback",
                strings.contains("回退到软件模拟"));
    }

    @Test
    public void ciRunsTheZeroDeviceDeviceValidationDryRun() throws IOException {
        String ci = read(".github/workflows/ci.yml");
        assertTrue("CI must run the AVF device-validation tool tests",
                ci.contains("tools/device-validation"));
        assertTrue("CI must run the explicit dry-run",
                ci.contains("run_avf_device_validation.py") && ci.contains("--dry-run"));
    }

    @Test
    public void executionSessionUsesDisplayChannelAndNoLegacyWaylandChannelMethodRemains()
            throws IOException {
        String sessionSource = read(
                "app/src/main/java/io/github/nyzeep/orchestella/ExecutionSession.java");
        assertTrue("ExecutionSession must expose displayChannel()",
                sessionSource.contains("DisplayChannel displayChannel()"));
        assertFalse("ExecutionSession must not retain waylandChannel()",
                sessionSource.contains("waylandChannel("));

        Path mainJava = repoRoot().resolve("app/src/main/java");
        try (Stream<Path> files = Files.walk(mainJava)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")
                    || path.toString().endsWith(".kt")).toList()) {
                String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                assertFalse("Production code must not declare or call legacy waylandChannel(): " + file,
                        source.contains("waylandChannel("));
            }
        }

        String hudController = read(
                "app/src/main/java/io/github/nyzeep/orchestella/WaylandSurfaceController.java");
        assertFalse("HudBadgeInfo.toBadgeText() must use RFB rather than Wayland",
                hudController.contains("\"Wayland ["));
    }

    private static String read(String relative) throws IOException {
        return new String(Files.readAllBytes(repoRoot().resolve(relative)), StandardCharsets.UTF_8);
    }

    private static Path repoRoot() {
        Path current = Paths.get("").toAbsolutePath();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("repository root not found from " + Paths.get("").toAbsolutePath());
    }
}
