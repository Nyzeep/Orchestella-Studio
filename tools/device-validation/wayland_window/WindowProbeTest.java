// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.File;

/** Runs on the desktop with a synthetic child, never on a real GPU. */
public final class WindowProbeTest {
    public static void main(String[] args) throws InterruptedException {
        String vk = "vk_1.1.1_type_1_driver_0_version_12_turnip_0_clip_0_0_clamp_1_geometry_1_point_0_ahb_1";
        String old = WindowProbe.cacheKey("test", 1, vk);
        if (!WindowProbe.reusable(old, "test", 1, vk) || WindowProbe.reusable(old, "other", 1, vk)
                || WindowProbe.reusable(old, "test", 2, vk)
                || WindowProbe.reusable(old, "test", 1, vk.replace("_version_12", "_version_13"))
                || WindowProbe.reusable(old, "test", 1, vk.replace("_ahb_1", "_ahb_0")))
            throw new AssertionError("cache binding");
        for (String bad : new String[]{"timeout", "vk_instance", "not_packaged", "vk_1.3",
                vk.replace("_type_1", "_type_4")}) {
            if (WindowProbe.reusable(WindowProbe.cacheKey("test", 1, bad), "test", 1, bad))
                throw new AssertionError("transient failure");
        }
        WindowProbe checks = new WindowProbe(new File("."));
        if (args.length == 0) {
            if (!"not_packaged".equals(checks.run("ahb"))) throw new AssertionError("missing helper");
        } else if (!"probe_failed".equals(checks.run("vk")) || !"bad_output".equals(checks.run("kgsl"))
                || !WindowProbe.EXACT.equals(checks.run("ahb"))) {
            throw new AssertionError("process boundary");
        }
    }
}
