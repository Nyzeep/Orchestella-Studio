package io.github.nyzeep.orchestella.runtime.capability;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * W04-08 pure-JVM contract tests for {@link UmlGpuCapabilityEvaluator} and
 * {@link UmlGpuRuntimeReceipt}.
 */
public final class UmlGpuCapabilityEvaluatorTest {
    public static void main(String[] arguments) {
        // Slice 1: Pre-launch assessment & receipt honesty invariants
        preLaunchAllowsTier1VulkanNativeAndZinkWhenAllGatesPass();
        preLaunchAllowsTier2Basic3dWithHonestBadgeAndNonProductivityFlag();
        preLaunchRejectsMissingQaChannelFullProfileOrBundledBackend();
        preLaunchRejectsUnprobedOrUnavailableHostPreflight();
        preLaunchNeverTrustsHardwareFlagForSoftwareRenderers();
        receiptEnforcesHonestyInvariantForAllSoftwareRenderers();
        receiptParsesValidJsonAndMapAndFailsClosedOnMalformedInput();

        // Slice 2: Runtime / session assessment (evaluateRuntime)
        runtimeDisabledOverridesEvenHardwareReceipt();
        runtimeActiveVerifiesTier1AndTier2GuestReceipts();
        runtimeRejectsSpoofedSoftwareReceiptsAndReportsFallback();
        runtimeFailsClosedWhenGuestProbePendingOrPreLaunchUnavailable();
        userFacingCopyCompliesWithGlossaryVocabulary();
        vulkan11AndZinkGl31StayTier2AndNeverLightTier1BlenderBadge();
    }

    private static void preLaunchAllowsTier1VulkanNativeAndZinkWhenAllGatesPass() {
        UmlGpuCapabilityEvaluator.Assessment nativeVk =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-native-1.2", true, "");
        assertTrue(nativeVk.available(), "vulkan-native-1.2 must be available when all gates pass");
        assertTrue(nativeVk.defaultEnabled(), "verified QA channel defaults GPU toggle to enabled");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK, nativeVk.tier(), "tier 1 mapping");
        assertTrue(nativeVk.productivityGl43OrVk12Ready(), "tier 1 is productivity GL4.3/VK1.2 ready");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE,
                nativeVk.fallbackReason(),
                "no fallback reason on tier 1");
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", nativeVk.statusBadgeText(), "tier 1 badge copy");
        assertEquals("UML GPU 硬件加速（Vulkan + Zink）", nativeVk.toggleLabel(), "toggle label copy");

        UmlGpuCapabilityEvaluator.Assessment zinkGl43 =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink-gl43", true, "");
        assertTrue(zinkGl43.available(), "vulkan-zink-gl43 must be available");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK, zinkGl43.tier(), "zink gl43 maps to tier 1");
        assertTrue(zinkGl43.productivityGl43OrVk12Ready(), "zink gl43 is productivity ready");
    }

    private static void preLaunchAllowsTier2Basic3dWithHonestBadgeAndNonProductivityFlag() {
        UmlGpuCapabilityEvaluator.Assessment basic3d =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "basic-3d", true, "missing geometryShader");
        assertTrue(basic3d.available(), "basic-3d is hardware accelerated tier 2");
        assertTrue(basic3d.defaultEnabled(), "tier 2 defaults enabled on verified QA channel");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, basic3d.tier(), "tier 2 enum");
        assertFalse(basic3d.productivityGl43OrVk12Ready(), "tier 2 must not claim GL 4.3/VK 1.2 productivity");
        assertEquals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE, basic3d.fallbackReason(), "no fallback");
        assertEquals(
                "GPU 硬件加速 (Vulkan/Zink 基础 3D)",
                basic3d.statusBadgeText(),
                "tier 2 must carry honest basic-3D badge");
    }

    private static void preLaunchRejectsMissingQaChannelFullProfileOrBundledBackend() {
        UmlGpuCapabilityEvaluator.Assessment noQa =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        false, true, true, "vulkan-zink-gl43", true, "");
        assertFalse(noQa.available(), "non-QA channel must be rejected");
        assertFalse(noQa.defaultEnabled(), "unavailable must not default enabled");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_QA_CHANNEL_REQUIRED,
                noQa.fallbackReason(),
                "QA channel blocker takes priority");
        assertEquals("2D 回退 (llvmpipe)", noQa.statusBadgeText(), "fallback badge");

        UmlGpuCapabilityEvaluator.Assessment fastProfile =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, false, true, "vulkan-zink-gl43", true, "");
        assertFalse(fastProfile.available(), "fast-up profile must be rejected");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_FULL_PROFILE_REQUIRED,
                fastProfile.fallbackReason(),
                "full profile blocker");

        UmlGpuCapabilityEvaluator.Assessment notBundled =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, false, "vulkan-zink-gl43", true, "");
        assertFalse(notBundled.available(), "unbundled host binary must be rejected");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_BACKEND_NOT_BUNDLED,
                notBundled.fallbackReason(),
                "unbundled blocker");
    }

    private static void preLaunchRejectsUnprobedOrUnavailableHostPreflight() {
        UmlGpuCapabilityEvaluator.Assessment unprobed =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(true, true, true, null, true, null);
        assertFalse(unprobed.available(), "null tier must fail-closed");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.UNAVAILABLE, unprobed.tier(), "null tier -> UNAVAILABLE");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE,
                unprobed.fallbackReason(),
                "null tier reason");

        UmlGpuCapabilityEvaluator.Assessment flagFalse =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink-gl43", false, "smoke failed");
        assertFalse(flagFalse.available(), "hardwareAccelerated=false must fail-closed");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_HOST_VULKAN_UNAVAILABLE,
                flagFalse.fallbackReason(),
                "flag false reason");
        assertEquals("smoke failed", flagFalse.diagnosticReason(), "preserves diagnostic reason");
    }

    private static void preLaunchNeverTrustsHardwareFlagForSoftwareRenderers() {
        String[] spoofedTokens = {
            "llvmpipe",
            "lavapipe",
            "LLVMPIPE",
            "Lavapipe CPU",
            "pixman",
            "softpipe",
            "SwiftShader",
            "cpu",
            "software"
        };
        for (String token : spoofedTokens) {
            UmlGpuCapabilityEvaluator.Assessment assessment =
                    UmlGpuCapabilityEvaluator.evaluatePreLaunch(true, true, true, token, true, "");
            assertFalse(
                    assessment.available(),
                    "spoofed software renderer '" + token + "' must never be available");
            assertFalse(assessment.defaultEnabled(), "spoofed renderer must not default enabled");
            assertFalse(
                    assessment.productivityGl43OrVk12Ready(),
                    "spoofed renderer must not claim productivity");
            assertEquals(
                    UmlGpuCapabilityEvaluator.Tier.LLVMPIPE,
                    assessment.tier(),
                    "software renderer '" + token + "' maps to LLVMPIPE");
            assertEquals(
                    UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                    assessment.fallbackReason(),
                    "software renderer '" + token + "' gets explicit rejection reason");
            assertEquals("2D 回退 (llvmpipe)", assessment.statusBadgeText(), "honest fallback badge");
        }
    }

    private static void receiptEnforcesHonestyInvariantForAllSoftwareRenderers() {
        String[] spoofedRenderers = {
            "lavapipe", "llvmpipe", "pixman", "softpipe", "SwiftShader", "cpu-vk", "software"
        };
        for (String renderer : spoofedRenderers) {
            UmlGpuRuntimeReceipt receipt =
                    new UmlGpuRuntimeReceipt(renderer, "4.5", "1.3.255", true, "", true, true);
            assertFalse(
                    receipt.isHardwareAccelerated(),
                    "receipt must force hardwareAccelerated=false for " + renderer);
            assertFalse(receipt.blenderGl43Supported(), "forced false blenderGl43 for " + renderer);
            assertFalse(receipt.blenderVk12Supported(), "forced false blenderVk12 for " + renderer);
            assertEquals(UmlGpuCapabilityEvaluator.Tier.LLVMPIPE, receipt.tier(), "tier LLVMPIPE for " + renderer);
            assertEquals(
                    UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                    receipt.fallbackReason(),
                    "rejection reason for " + renderer);
        }
    }

    private static void receiptParsesValidJsonAndMapAndFailsClosedOnMalformedInput() {
        String validJson =
                "{\"renderer\":\"vulkan-zink\",\"gl_version\":\"4.6\",\"vk_api_version\":\"1.3.255\","
                        + "\"hardware_accelerated\":true,\"fallback_reason\":\"\","
                        + "\"blender_gl43_supported\":true,\"blender_vk12_supported\":true}";
        UmlGpuRuntimeReceipt parsed = UmlGpuRuntimeReceipt.fromJson(validJson);
        assertTrue(parsed.isHardwareAccelerated(), "valid vulkan-zink JSON is hardware accelerated");
        assertEquals("vulkan-zink", parsed.renderer(), "renderer");
        assertEquals("4.6", parsed.glVersion(), "gl_version");
        assertEquals("1.3.255", parsed.vkApiVersion(), "vk_api_version");
        assertTrue(parsed.blenderGl43Supported(), "blender_gl43_supported");
        assertTrue(parsed.blenderVk12Supported(), "blender_vk12_supported");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK, parsed.tier(), "tier");

        // Spoofed JSON claiming lavapipe is hardware_accelerated=true must still be forced false.
        String spoofJson =
                "{\"renderer\":\"lavapipe\",\"gl_version\":\"4.5\",\"vk_api_version\":\"1.3\","
                        + "\"hardware_accelerated\":true}";
        UmlGpuRuntimeReceipt spoofed = UmlGpuRuntimeReceipt.fromJson(spoofJson);
        assertFalse(spoofed.isHardwareAccelerated(), "lavapipe JSON must be forced false");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                spoofed.fallbackReason(),
                "lavapipe JSON rejection reason");

        // Map with version inference (without explicit blender_* flags)
        Map<String, Object> inferredMap = new LinkedHashMap<>();
        inferredMap.put("renderer", "vulkan-zink");
        inferredMap.put("gl_version", "4.5 (Core Profile)");
        inferredMap.put("vk_api_version", "1.2.198");
        inferredMap.put("hardware_accelerated", Boolean.TRUE);
        UmlGpuRuntimeReceipt inferred = UmlGpuRuntimeReceipt.fromMap(inferredMap);
        assertTrue(inferred.isHardwareAccelerated(), "inferred map hardware accelerated");
        assertTrue(inferred.blenderGl43Supported(), "inferred GL 4.5 >= 4.3");
        assertTrue(inferred.blenderVk12Supported(), "inferred VK 1.2 >= 1.2");

        // Malformed / null JSON must never throw and must fail-closed.
        UmlGpuRuntimeReceipt bad = UmlGpuRuntimeReceipt.fromJson("{not-valid-json");
        assertFalse(bad.isHardwareAccelerated(), "malformed JSON must fail-closed");
        assertFalse(bad.fallbackReason().isEmpty(), "malformed JSON carries fallback reason");

        UmlGpuRuntimeReceipt empty = UmlGpuRuntimeReceipt.fromJson(null);
        assertFalse(empty.isHardwareAccelerated(), "null JSON must fail-closed");
    }

    private static void runtimeDisabledOverridesEvenHardwareReceipt() {
        UmlGpuCapabilityEvaluator.Assessment preLaunch =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-native-1.2", true, "");
        UmlGpuRuntimeReceipt hwReceipt =
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.6", "1.3.255", true, "", true, true);

        UmlGpuCapabilityEvaluator.RuntimeVerdict verdict =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, false, hwReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.DISABLED, verdict.state(), "user disabled state");
        assertFalse(verdict.hardwareAccelerated(), "user disabled must never report hardware accelerated");
        assertFalse(verdict.productivityGl43OrVk12Ready(), "disabled is not productivity ready");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_USER_DISABLED,
                verdict.fallbackReason(),
                "user disabled reason");
        assertEquals("2D 回退 (llvmpipe)", verdict.statusBadgeText(), "disabled badge");
    }

    private static void runtimeActiveVerifiesTier1AndTier2GuestReceipts() {
        UmlGpuCapabilityEvaluator.Assessment preLaunch =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink-gl43", true, "");

        UmlGpuRuntimeReceipt zinkReceipt =
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.6", "1.3.255", true, "", true, true);
        UmlGpuCapabilityEvaluator.RuntimeVerdict tier1 =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, zinkReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, tier1.state(), "tier 1 active");
        assertTrue(tier1.hardwareAccelerated(), "tier 1 hardware accelerated");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.VULKAN_ZINK, tier1.tier(), "tier 1");
        assertTrue(tier1.productivityGl43OrVk12Ready(), "tier 1 blender GL4.3/VK1.2 ready");
        assertEquals(UmlGpuCapabilityEvaluator.FALLBACK_REASON_NONE, tier1.fallbackReason(), "no fallback");
        assertEquals("GPU 硬件加速 (Vulkan/Zink)", tier1.statusBadgeText(), "tier 1 badge");
        assertEquals("4.6", tier1.glVersion(), "gl version propagated");
        assertEquals("1.3.255", tier1.vkApiVersion(), "vk version propagated");

        // Also allow null preLaunch when only a verified guest receipt is present (e.g. HUD).
        UmlGpuCapabilityEvaluator.RuntimeVerdict hudOnly =
                UmlGpuCapabilityEvaluator.evaluateRuntime(null, true, zinkReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, hudOnly.state(), "HUD-only active");
        assertTrue(hudOnly.hardwareAccelerated(), "HUD-only hardware accelerated");

        UmlGpuRuntimeReceipt basicReceipt =
                new UmlGpuRuntimeReceipt("vulkan-gles3", "3.2", "1.1.0", true, "", false, false);
        UmlGpuCapabilityEvaluator.RuntimeVerdict tier2 =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, basicReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, tier2.state(), "tier 2 active");
        assertTrue(tier2.hardwareAccelerated(), "tier 2 hardware accelerated");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, tier2.tier(), "tier 2 enum");
        assertFalse(tier2.productivityGl43OrVk12Ready(), "tier 2 not productivity GL4.3/VK1.2 ready");
        assertEquals("GPU 硬件加速 (Vulkan/Zink 基础 3D)", tier2.statusBadgeText(), "tier 2 badge");
    }

    private static void runtimeRejectsSpoofedSoftwareReceiptsAndReportsFallback() {
        UmlGpuCapabilityEvaluator.Assessment preLaunch =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-native-1.2", true, "");

        UmlGpuRuntimeReceipt lavapipeSpoof =
                UmlGpuRuntimeReceipt.fromJson(
                        "{\"renderer\":\"lavapipe\",\"gl_version\":\"4.5\",\"vk_api_version\":\"1.3\","
                                + "\"hardware_accelerated\":true,\"blender_gl43_supported\":true}");
        UmlGpuCapabilityEvaluator.RuntimeVerdict rejected =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, lavapipeSpoof);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, rejected.state(), "spoof -> FALLBACK");
        assertFalse(rejected.hardwareAccelerated(), "spoof must never be hardwareAccelerated");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.LLVMPIPE, rejected.tier(), "spoof tier LLVMPIPE");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED,
                rejected.fallbackReason(),
                "spoof rejection reason");
        assertEquals("2D 回退 (llvmpipe)", rejected.statusBadgeText(), "honest fallback badge");

        UmlGpuRuntimeReceipt pixmanFallback =
                new UmlGpuRuntimeReceipt(
                        "pixman", "", "", false, "LABWC_GLES2_FAILED", false, false);
        UmlGpuCapabilityEvaluator.RuntimeVerdict compositorFallback =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunch, true, pixmanFallback);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, compositorFallback.state(), "pixman -> FALLBACK");
        assertFalse(compositorFallback.hardwareAccelerated(), "pixman not hardware accelerated");
        assertEquals("LABWC_GLES2_FAILED", compositorFallback.fallbackReason(), "preserves compositor reason");
        assertEquals("2D 回退 (llvmpipe)", compositorFallback.statusBadgeText(), "pixman badge");
    }

    private static void runtimeFailsClosedWhenGuestProbePendingOrPreLaunchUnavailable() {
        UmlGpuCapabilityEvaluator.Assessment preLaunchReady =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "vulkan-zink-gl43", true, "");

        UmlGpuCapabilityEvaluator.RuntimeVerdict pending =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunchReady, true, null);
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.PENDING_GUEST_PROBE,
                pending.state(),
                "null guest receipt with ready prelaunch is PENDING_GUEST_PROBE");
        assertFalse(pending.hardwareAccelerated(), "unverified guest probe must not claim active hardware");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_PENDING_GUEST_PROBE,
                pending.fallbackReason(),
                "pending probe reason");
        assertEquals("2D 回退 (llvmpipe)", pending.statusBadgeText(), "unverified badge stays honest");

        UmlGpuCapabilityEvaluator.Assessment preLaunchBlocked =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        false, true, true, "vulkan-zink-gl43", true, "");
        UmlGpuRuntimeReceipt hwReceipt =
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.6", "1.3.255", true, "", true, true);
        UmlGpuCapabilityEvaluator.RuntimeVerdict blocked =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunchBlocked, true, hwReceipt);
        assertEquals(
                UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK,
                blocked.state(),
                "unavailable preLaunch blocks hardware claim even with receipt");
        assertFalse(blocked.hardwareAccelerated(), "blocked prelaunch is not hardware accelerated");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_QA_CHANNEL_REQUIRED,
                blocked.fallbackReason(),
                "preserves preLaunch blocker reason");

        UmlGpuCapabilityEvaluator.RuntimeVerdict blockedNoReceipt =
                UmlGpuCapabilityEvaluator.evaluateRuntime(preLaunchBlocked, true, null);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, blockedNoReceipt.state(), "blocked without receipt");
        assertEquals(
                UmlGpuCapabilityEvaluator.FALLBACK_REASON_QA_CHANNEL_REQUIRED,
                blockedNoReceipt.fallbackReason(),
                "preserves preLaunch blocker without receipt");
    }

    private static void userFacingCopyCompliesWithGlossaryVocabulary() {
        String[] userTexts = {
            UmlGpuCapabilityEvaluator.TOGGLE_LABEL,
            UmlGpuCapabilityEvaluator.BADGE_VULKAN_ZINK,
            UmlGpuCapabilityEvaluator.BADGE_BASIC_3D,
            UmlGpuCapabilityEvaluator.BADGE_LLVMPIPE_FALLBACK
        };
        for (String text : userTexts) {
            String lower = text.toLowerCase(java.util.Locale.ROOT);
            assertFalse(lower.contains("backend"), "GLOSSARY forbids 'backend' in user copy: " + text);
            assertFalse(lower.contains("engine"), "GLOSSARY forbids 'engine' in user copy: " + text);
        }
    }

    private static void vulkan11AndZinkGl31StayTier2AndNeverLightTier1BlenderBadge() {
        // 1. Pre-launch tokens explicitly indicating Vulkan 1.1 (such as device-4k 1.1.128) stay Tier 2.
        for (String tier11Token : new String[] {
                "vulkan-1.1.128",
                "vulkan-native-1.1",
                "zink Vulkan 1.1(Adreno (TM) 640)"
        }) {
            UmlGpuCapabilityEvaluator.Assessment vk11Pre =
                    UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                            true, true, true, tier11Token, true, "Vulkan 1.1 cap");
            assertTrue(vk11Pre.available(), tier11Token + " is still base-3D available");
            assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, vk11Pre.tier(), tier11Token + " -> BASIC_3D");
            assertFalse(vk11Pre.productivityGl43OrVk12Ready(), tier11Token + " must not claim Tier 1 productivity");
            assertEquals(UmlGpuCapabilityEvaluator.BADGE_BASIC_3D, vk11Pre.statusBadgeText(), tier11Token + " badge");
        }

        // 2. Guest receipt with Zink + OpenGL 3.1 + Vulkan 1.1.128 (device-4k reality) MUST stay Tier 2.
        UmlGpuCapabilityEvaluator.Assessment basicPre =
                UmlGpuCapabilityEvaluator.evaluatePreLaunch(
                        true, true, true, "basic-3d", true, "Adreno Vulkan 1.1.128");
        UmlGpuRuntimeReceipt device4kReceipt =
                UmlGpuRuntimeReceipt.fromJson(
                        "{\"renderer\":\"zink Vulkan 1.1(Adreno (TM) 640)\","
                                + "\"gl_version\":\"3.1 Mesa 25.0.7\","
                                + "\"vk_api_version\":\"1.1.128\","
                                + "\"hardware_accelerated\":true}");
        UmlGpuCapabilityEvaluator.RuntimeVerdict device4kVerdict =
                UmlGpuCapabilityEvaluator.evaluateRuntime(basicPre, true, device4kReceipt);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.ACTIVE, device4kVerdict.state(), "device-4k base 3D active");
        assertTrue(device4kVerdict.hardwareAccelerated(), "device-4k base 3D hardware accelerated");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, device4kVerdict.tier(), "device-4k -> BASIC_3D");
        assertFalse(device4kVerdict.productivityGl43OrVk12Ready(), "device-4k must not claim Tier 1 Blender");
        assertEquals(UmlGpuCapabilityEvaluator.BADGE_BASIC_3D, device4kVerdict.statusBadgeText(), "device-4k Tier 2 badge");

        // 3. Even if a receipt claims GL 4.3, Vulkan 1.1.128 (< 1.2) MUST NOT light Tier 1 Blender readiness.
        UmlGpuRuntimeReceipt vk11OnlyGl43 =
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.3", "1.1.128", true, "", true, false);
        UmlGpuCapabilityEvaluator.RuntimeVerdict vk11Verdict =
                UmlGpuCapabilityEvaluator.evaluateRuntime(basicPre, true, vk11OnlyGl43);
        assertEquals(UmlGpuCapabilityEvaluator.Tier.BASIC_3D, vk11Verdict.tier(), "VK 1.1.128 stays BASIC_3D");
        assertFalse(vk11Verdict.productivityGl43OrVk12Ready(), "VK 1.1.128 cannot pass Tier 1 Blender gate");
        assertEquals(UmlGpuCapabilityEvaluator.BADGE_BASIC_3D, vk11Verdict.statusBadgeText(), "VK 1.1.128 badge stays Tier 2");

        // 4. llvmpipe with high GL version still falls back to Table C (LLVMPIPE).
        UmlGpuRuntimeReceipt llvmpipeHighGl =
                UmlGpuRuntimeReceipt.fromJson(
                        "{\"renderer\":\"llvmpipe (LLVM 19.1.7, 128 bits)\","
                                + "\"gl_version\":\"4.5 (Core Profile) Mesa 25.0.7\","
                                + "\"vk_api_version\":\"1.1.128\","
                                + "\"hardware_accelerated\":true}");
        UmlGpuCapabilityEvaluator.RuntimeVerdict llvmpipeVerdict =
                UmlGpuCapabilityEvaluator.evaluateRuntime(basicPre, true, llvmpipeHighGl);
        assertEquals(UmlGpuCapabilityEvaluator.RuntimeState.FALLBACK, llvmpipeVerdict.state(), "llvmpipe -> FALLBACK");
        assertFalse(llvmpipeVerdict.hardwareAccelerated(), "llvmpipe not hardware accelerated");
        assertFalse(llvmpipeVerdict.productivityGl43OrVk12Ready(), "llvmpipe never passes Tier 1");
        assertEquals(UmlGpuCapabilityEvaluator.Tier.LLVMPIPE, llvmpipeVerdict.tier(), "llvmpipe -> Tier.LLVMPIPE");

        // 5. Blank/empty vkApiVersion or glVersion must NEVER allow Tier 1 productivity even if flags claim true.
        for (UmlGpuRuntimeReceipt missingVersion : new UmlGpuRuntimeReceipt[] {
                new UmlGpuRuntimeReceipt("vulkan-zink", "", "", true, "", true, true),
                new UmlGpuRuntimeReceipt("vulkan-zink", "4.5", "", true, "", true, true),
                new UmlGpuRuntimeReceipt("vulkan-zink", "", "1.3.255", true, "", true, true)
        }) {
            UmlGpuCapabilityEvaluator.RuntimeVerdict downgraded =
                    UmlGpuCapabilityEvaluator.evaluateRuntime(basicPre, true, missingVersion);
            assertFalse(
                    downgraded.productivityGl43OrVk12Ready(),
                    "blank version receipt must not claim Tier 1 productivity");
            assertEquals(
                    UmlGpuCapabilityEvaluator.Tier.BASIC_3D,
                    downgraded.tier(),
                    "blank version receipt downgrades to BASIC_3D");
            assertEquals(
                    UmlGpuCapabilityEvaluator.BADGE_BASIC_3D,
                    downgraded.statusBadgeText(),
                    "blank version receipt keeps Tier 2 badge");
        }
    }

    private static void assertTrue(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }

    private static void assertFalse(boolean condition, String description) {
        assertTrue(!condition, description);
    }

    private static void assertEquals(Object expected, Object actual, String description) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(description + ": expected=" + expected + ", actual=" + actual);
        }
    }
}
