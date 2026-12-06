package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.Test;

/**
 * Verifies that Guest graphics environment scripts and automated verification tools
 * (Ticket 58) are packaged into Android application assets and toolchains with Unix LF
 * line endings and matching source content verbatim.
 */
public final class GuestGraphicsConfigPackagingTest {

    private static Path getAssetsShellDir() {
        Path direct = Paths.get("src", "main", "assets", "shell");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path fromRoot = Paths.get("app", "src", "main", "assets", "shell");
        if (Files.isDirectory(fromRoot)) {
            return fromRoot;
        }
        return direct;
    }

    private static Path getGuestAssetsShellDir() {
        Path direct = Paths.get("guest-assets", "shell");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Paths.get("..", "guest-assets", "shell");
        if (Files.isDirectory(parent)) {
            return parent;
        }
        return direct;
    }

    private static Path getToolsGpuDir() {
        Path direct = Paths.get("tools", "gpu");
        if (Files.isDirectory(direct)) {
            return direct;
        }
        Path parent = Paths.get("..", "tools", "gpu");
        if (Files.isDirectory(parent)) {
            return parent;
        }
        return direct;
    }

    @Test
    public void packagedGraphicsScriptAssetExistsAndUsesLfLineEndingsOnly() throws IOException {
        Path graphicsAsset = getAssetsShellDir().resolve("10-orchestella-graphics.sh");
        assertTrue("10-orchestella-graphics.sh must exist in app assets", Files.exists(graphicsAsset));
        assertTrue("10-orchestella-graphics.sh must not be empty", Files.size(graphicsAsset) > 0);

        byte[] bytes = Files.readAllBytes(graphicsAsset);
        String content = new String(bytes, StandardCharsets.UTF_8);
        assertFalse("Graphics asset must not contain CR line endings", content.contains("\r"));
        assertTrue("Graphics asset must start with POSIX shebang", content.startsWith("#!/bin/sh"));
    }

    @Test
    public void packagedGraphicsScriptConfiguresHonestVulkanZinkAndNeverSpoofsGlVersion() throws IOException {
        Path graphicsAsset = getAssetsShellDir().resolve("10-orchestella-graphics.sh");
        byte[] bytes = Files.readAllBytes(graphicsAsset);
        String content = new String(bytes, StandardCharsets.UTF_8);

        assertTrue("Must configure Mesa Zink via GALLIUM_DRIVER=zink", content.contains("export GALLIUM_DRIVER=zink"));
        assertTrue("Must wire verified Vulkan ICD via VK_ICD_FILENAMES", content.contains("export VK_ICD_FILENAMES="));
        assertTrue("Must export ORCHESTELLA_GRAPHICS_BACKEND=vulkan-zink", content.contains("export ORCHESTELLA_GRAPHICS_BACKEND=vulkan-zink"));
        assertTrue("Must support Tier 2 basic-3d vulkan-gles3", content.contains("export ORCHESTELLA_GRAPHICS_BACKEND=vulkan-gles3"));
        assertTrue("Must keep legacy VirGL fallback without version spoofing", content.contains("export GALLIUM_DRIVER=virgl"));

        // W04-08 honesty invariants: NEVER spoof OpenGL / GLES versions via Mesa overrides.
        assertFalse("Must NEVER export MESA_GL_VERSION_OVERRIDE=", content.contains("MESA_GL_VERSION_OVERRIDE="));
        assertFalse("Must NEVER export MESA_GLES_VERSION_OVERRIDE=", content.contains("MESA_GLES_VERSION_OVERRIDE="));
        assertTrue("Must explicitly unset MESA_GL_VERSION_OVERRIDE", content.contains("unset MESA_GL_VERSION_OVERRIDE"));
        assertTrue("Must explicitly unset MESA_GLES_VERSION_OVERRIDE", content.contains("unset MESA_GLES_VERSION_OVERRIDE"));
    }

    @Test
    public void packagedGraphicsScriptImplementsLlvmpipeFallbackAndCpuRendererRejection() throws IOException {
        Path graphicsAsset = getAssetsShellDir().resolve("10-orchestella-graphics.sh");
        byte[] bytes = Files.readAllBytes(graphicsAsset);
        String content = new String(bytes, StandardCharsets.UTF_8);

        assertTrue("Must export GALLIUM_DRIVER=llvmpipe on fallback", content.contains("export GALLIUM_DRIVER=llvmpipe"));
        assertTrue("Must export ORCHESTELLA_GRAPHICS_BACKEND=llvmpipe on fallback", content.contains("export ORCHESTELLA_GRAPHICS_BACKEND=llvmpipe"));
        assertTrue("Must export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=0 on fallback", content.contains("export ORCHESTELLA_GPU_HARDWARE_ACCELERATED=0"));
        assertTrue("Must unset VK_ICD_FILENAMES on fallback", content.contains("unset VK_ICD_FILENAMES"));

        // Escape hatches: env var and /proc/cmdline
        assertTrue("Must support ORCHESTELLA_GPU_DISABLED override", content.contains("ORCHESTELLA_GPU_DISABLED"));
        assertTrue("Must support /proc/cmdline orchestella.gpu=0 disable token", content.contains("orchestella\\.gpu=0"));

        // Explicit CPU / software renderer denylist
        assertTrue("Must reject lavapipe CPU Vulkan ICD", content.contains("lavapipe"));
        assertTrue("Must reject llvmpipe software renderer", content.contains("llvmpipe"));
        assertTrue("Must reject softpipe software renderer", content.contains("softpipe"));
        assertTrue("Must reject swrast software renderer", content.contains("swrast"));
        assertTrue("Must reject swiftshader software renderer", content.contains("swiftshader"));
        assertTrue("Must reject VK_PHYSICAL_DEVICE_TYPE_CPU", content.contains("physical_device_type_cpu"));
        assertTrue("Must report cpu-vulkan-rejected fallback reason", content.contains("cpu-vulkan-rejected"));
    }

    @Test
    public void packagedGraphicsAssetMatchesGuestAssetsSourceVerbatim() throws IOException {
        Path sourceDir = getGuestAssetsShellDir();
        Path targetDir = getAssetsShellDir();

        if (Files.isDirectory(sourceDir)) {
            Path canonicalSrc = sourceDir.resolve("10-orchestella-graphics.sh");
            assertTrue("Source graphics script must exist: " + canonicalSrc, Files.exists(canonicalSrc));
            byte[] canonicalBytes = Files.readAllBytes(canonicalSrc);

            for (String fileName : new String[] {"10-orchestella-graphics.sh", "10-droidlayer-graphics.sh"}) {
                Path src = sourceDir.resolve(fileName);
                Path tgt = targetDir.resolve(fileName);
                assertTrue("Source graphics script must exist: " + src, Files.exists(src));
                assertTrue("Packaged graphics asset must exist: " + tgt, Files.exists(tgt));
                assertArrayEquals(
                        "Source " + fileName + " must match canonical 10-orchestella-graphics.sh",
                        canonicalBytes,
                        Files.readAllBytes(src));
                assertArrayEquals(
                        "Packaged " + fileName + " must match canonical source verbatim",
                        canonicalBytes,
                        Files.readAllBytes(tgt));
            }
        }
    }

    @Test
    public void verifyVirglSmokeScriptExistsInToolsGpu() throws IOException {
        Path smokeScript = getToolsGpuDir().resolve("verify-virgl-smoke.sh");
        assertTrue("tools/gpu/verify-virgl-smoke.sh must exist", Files.exists(smokeScript));
        assertTrue("verify-virgl-smoke.sh must not be empty", Files.size(smokeScript) > 0);

        byte[] bytes = Files.readAllBytes(smokeScript);
        String content = new String(bytes, StandardCharsets.UTF_8);
        assertFalse("verify-virgl-smoke.sh must not contain CR line endings", content.contains("\r"));
        assertTrue("verify-virgl-smoke.sh must start with shebang", content.startsWith("#!/"));

        assertTrue("Smoke script must probe /dev/dri/card0", content.contains("/dev/dri/card0"));
        assertTrue("Smoke script must probe /dev/dri/renderD128", content.contains("/dev/dri/renderD128"));
        assertTrue("Smoke script must query GL_RENDERER", content.contains("GL_RENDERER"));
        assertTrue("Smoke script must support glmark2-es2 benchmark", content.contains("glmark2-es2"));
    }
}
