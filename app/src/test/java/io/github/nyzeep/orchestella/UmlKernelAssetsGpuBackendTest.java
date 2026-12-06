package io.github.nyzeep.orchestella;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.nyzeep.orchestella.runtime.engineuml.UmlKernelPayloadContract.FailureCode;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * W04-07 optional QA GPU backend ({@code uml-vk-host-arm64}) pin registry and
 * payload verification contract tests.
 */
public final class UmlKernelAssetsGpuBackendTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File libDir;

    @Before
    public void setUp() {
        libDir = new File(tmp.getRoot(), "native-lib");
        assertTrue(libDir.mkdirs());
    }

    private File placeBinary(String name, String content) throws IOException {
        File file = new File(libDir, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(file.setExecutable(true));
        return file;
    }

    @Test
    public void pinRegistryUsesDisjointKeysAndValidPackagedPlacement() {
        Map<String, String> gpuPins = UmlKernelAssets.GpuBackend.pins();
        Map<String, String> fastPins = UmlKernelAssets.FastProfile.pins();
        Map<String, String> fullPins = UmlKernelAssets.FullProfile.pins();

        assertEquals("uml-vk-host-arm64", UmlKernelAssets.GpuBackend.PROFILE_ID);
        assertEquals("uml-gpu-backend-v1.sha256", UmlKernelAssets.GpuBackend.BUNDLED_MANIFEST_FILE_NAME);
        assertEquals("libuml_vk_host.so", UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
        assertEquals("uml-vk-host", UmlKernelAssets.GpuBackend.HOST_ARTIFACT);
        assertEquals("v1.4.309", UmlKernelAssets.GpuBackend.VK_XML_TAG);
        assertEquals(
                "26a2b1c954526c92fb4e2178e1b3ed3eddfacd6f1b64897c0e7ef6feebf30c82",
                UmlKernelAssets.GpuBackend.VK_XML_SHA256);

        assertEquals(1, gpuPins.size());
        assertTrue(gpuPins.containsKey(UmlKernelAssets.GpuBackend.HOST_ARTIFACT));
        String pin = gpuPins.get(UmlKernelAssets.GpuBackend.HOST_ARTIFACT);
        assertTrue("pin must be 64 lowercase hex chars", pin.matches("[0-9a-f]{64}"));

        for (String key : gpuPins.keySet()) {
            assertFalse("GpuBackend key must not collide with FastProfile: " + key,
                    fastPins.containsKey(key));
            assertFalse("GpuBackend key must not collide with FullProfile: " + key,
                    fullPins.containsKey(key));
        }

        assertEquals(
                UmlKernelAssets.GpuBackend.HOST_LIB_NAME,
                UmlKernelAssets.GpuBackend.packagedLibName(UmlKernelAssets.GpuBackend.HOST_ARTIFACT));
        try {
            UmlKernelAssets.GpuBackend.packagedLibName("unknown-artifact");
            fail("expected IllegalArgumentException for unmapped GPU backend artifact");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("unknown-artifact"));
        }

        Map<String, String> packagedPins = UmlKernelAssets.GpuBackend.packagedPins();
        assertEquals(Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, pin), packagedPins);
    }

    @Test
    public void missingNativeDirOrMissingBinaryFailsWithMissingPayload() {
        Map<String, String> expected = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "a".repeat(64));

        UmlKernelAssets.GpuBackendVerificationResult missingDir =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(
                        new File(tmp.getRoot(), "does-not-exist"), expected, expected);
        assertFalse(missingDir.ok());
        assertEquals(FailureCode.MISSING_PAYLOAD, missingDir.failureCode());
        assertNull(missingDir.binaryPath());

        UmlKernelAssets.GpuBackendVerificationResult missingFile =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, expected, expected);
        assertFalse(missingFile.ok());
        assertEquals(FailureCode.MISSING_PAYLOAD, missingFile.failureCode());
        assertNull(missingFile.binaryPath());
    }

    @Test
    public void emptyBinaryFailsWithMissingPayload() throws IOException {
        File empty = new File(libDir, UmlKernelAssets.GpuBackend.HOST_LIB_NAME);
        assertTrue(empty.createNewFile());
        Map<String, String> expected = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "a".repeat(64));

        UmlKernelAssets.GpuBackendVerificationResult result =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, expected, expected);

        assertFalse(result.ok());
        assertEquals(FailureCode.MISSING_PAYLOAD, result.failureCode());
        assertTrue(result.detail().contains("empty"));
        assertNull(result.binaryPath());
    }

    @Test
    public void nonExecutableBinaryFailsOnPosixOrVerifiesDigestOnWindows() throws IOException {
        File binary = placeBinary(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "vk-host-elf-bytes");
        binary.setExecutable(false);
        String sha = UmlKernelAssets.sha256Hex(binary);
        Map<String, String> pins = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, sha);

        UmlKernelAssets.GpuBackendVerificationResult result =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, pins, pins);

        if (!binary.canExecute()) {
            assertFalse(result.ok());
            assertEquals(FailureCode.MISSING_PAYLOAD, result.failureCode());
            assertTrue(result.detail().contains("non-executable"));
            assertNull(result.binaryPath());
        } else {
            assertTrue(result.ok());
            assertNull(result.failureCode());
            assertEquals(binary.getAbsolutePath(), result.binaryPath());
        }
    }

    @Test
    public void manifestMismatchOrMissingManifestFailsWithManifestApkMismatch() throws IOException {
        File binary = placeBinary(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "vk-host-elf-bytes");
        String sha = UmlKernelAssets.sha256Hex(binary);
        Map<String, String> expected = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, sha);
        Map<String, String> wrongManifest = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "c".repeat(64));

        UmlKernelAssets.GpuBackendVerificationResult mismatch =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, wrongManifest, expected);
        assertFalse(mismatch.ok());
        assertEquals(FailureCode.MANIFEST_APK_MISMATCH, mismatch.failureCode());
        assertNull(mismatch.binaryPath());

        UmlKernelAssets.GpuBackendVerificationResult missingManifest =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, Map.of(), expected);
        assertFalse(missingManifest.ok());
        assertEquals(FailureCode.MANIFEST_APK_MISMATCH, missingManifest.failureCode());

        UmlKernelAssets.GpuBackendVerificationResult missingExpectedPin =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, expected, Map.of());
        assertFalse(missingExpectedPin.ok());
        assertEquals(FailureCode.MANIFEST_APK_MISMATCH, missingExpectedPin.failureCode());
    }

    @Test
    public void tamperedBinaryFailsWithSha256Mismatch() throws IOException {
        placeBinary(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "tampered-vk-host");
        Map<String, String> pins = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "b".repeat(64));

        UmlKernelAssets.GpuBackendVerificationResult result =
                UmlKernelAssets.GpuBackend.verifyGpuBackendPayload(libDir, pins, pins);

        assertFalse(result.ok());
        assertEquals(FailureCode.SHA256_MISMATCH, result.failureCode());
        assertNull(result.binaryPath());
        assertTrue(result.detail().contains("expected=" + "b".repeat(64)));
    }

    @Test
    public void matchingBinaryAndManifestPasses() throws IOException {
        File binary = placeBinary(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, "valid-vk-host-binary");
        String sha = UmlKernelAssets.sha256Hex(binary);
        Map<String, String> pins = Map.of(UmlKernelAssets.GpuBackend.HOST_LIB_NAME, sha);

        UmlKernelAssets.GpuBackendVerificationResult result =
                UmlKernelAssets.verifyGpuBackendPayload(libDir, pins, pins);

        assertTrue(result.ok());
        assertNull(result.failureCode());
        assertEquals(binary.getAbsolutePath(), result.binaryPath());
        assertTrue(result.detail().contains(UmlKernelAssets.GpuBackend.PROFILE_ID));
    }
}
