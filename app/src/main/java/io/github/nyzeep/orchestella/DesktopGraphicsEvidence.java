package io.github.nyzeep.orchestella;

import io.github.nyzeep.orchestella.runtime.capability.UmlGpuCapabilityEvaluator;
import io.github.nyzeep.orchestella.runtime.capability.UmlGpuRuntimeReceipt;
import org.json.JSONObject;

/** A single desktop STATUS. A captured buffer does not prove presentation or GPU rendering. */
public record DesktopGraphicsEvidence(
        boolean captured, boolean interactive, boolean pixman, UmlGpuRuntimeReceipt gpu) {
    private static final DesktopGraphicsEvidence EMPTY =
            new DesktopGraphicsEvidence(false, false, false, null);

    public static DesktopGraphicsEvidence read(JSONObject guest) {
        if (guest == null
                || !Integer.valueOf(1).equals(guest.opt("version"))
                || !"desktop-labwc".equals(guest.opt("profile"))
                || !Boolean.TRUE.equals(guest.opt("installed"))
                || !("awaiting-frame".equals(guest.opt("state")) || "ready".equals(guest.opt("state")))
                || !"verified".equals(guest.opt("protocols"))
                || !"verified".equals(guest.opt("capture"))
                || !(guest.opt("generation") instanceof String generation)
                || !(guest.opt("capture_generation") instanceof String capture)
                || !(guest.opt("capture_width") instanceof Integer width)
                || !(guest.opt("capture_height") instanceof Integer height)
                // Check the same size and generation limits without touching the live frame gate.
                || !new DesktopPresentationGate().observe(generation, capture, width, height, 0L)) {
            return EMPTY;
        }
        JSONObject input = guest.optJSONObject("input");
        boolean interactive = input != null && Boolean.TRUE.equals(input.opt("keyboard"))
                && Boolean.TRUE.equals(input.opt("pointer"));
        return new DesktopGraphicsEvidence(true, interactive,
                "pixman".equals(guest.opt("compositor_renderer")), gpuReceipt(guest));
    }

    private static UmlGpuRuntimeReceipt gpuReceipt(JSONObject guest) {
        if (!(guest.opt("renderer") instanceof String renderer)
                || !(guest.opt("hardware_accelerated") instanceof Boolean accelerated)) return null;
        String vk = guest.optString("vk_api_version", "");
        String reason = guest.optString("fallback_reason", "");
        if (accelerated && UmlGpuCapabilityEvaluator.isSoftwareRendererToken(renderer)) {
            return UmlGpuRuntimeReceipt.softwareFallback(
                    renderer, UmlGpuCapabilityEvaluator.FALLBACK_REASON_CPU_SOFTWARE_RENDERER_REJECTED);
        }
        // Only profilectl's client Vulkan paths are UML hardware candidates. A VirGL
        // device or a compositor renderer by itself cannot prove client acceleration.
        if (accelerated && (!("vulkan-zink".equals(renderer) || "vulkan-gles3".equals(renderer))
                || !vk.matches("[1-9][0-9]{0,2}\\.[0-9]{1,3}(\\.[0-9]{1,4})?")
                || !(reason.isEmpty() || "NONE".equals(reason)))) {
            return null;
        }
        return new UmlGpuRuntimeReceipt(renderer, guest.optString("gl_version", ""), vk,
                accelerated, reason, Boolean.TRUE.equals(guest.opt("blender_gl43_supported")),
                Boolean.TRUE.equals(guest.opt("blender_vk12_supported")));
    }
}
