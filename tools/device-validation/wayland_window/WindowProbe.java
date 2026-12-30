// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Diagnostics only. The guest's TCP stream cannot supply a hardware buffer handle. */
final class WindowProbe {
    static final String EXACT = "ahb_host_rgba8_exact";
    private final File binary;

    WindowProbe(File nativeDir) {
        binary = new File(nativeDir, "liboe_window_probe.so");
    }

    static boolean reusable(String previous, String fingerprint, long updated, String vk) {
        return !fingerprint.isEmpty() && !"unknown".equals(fingerprint) && updated > 0
                && vk.matches("vk_[0-9]+\\.[0-9]+\\.[0-9]+_type_[12]_driver_[0-9]+_version_[0-9]+_turnip_[01]"
                        + "_clip_[01]_[01]_clamp_[01]_geometry_[01]_point_[01]_ahb_[01]")
                && cacheKey(fingerprint, updated, vk).equals(previous);
    }

    static String cacheKey(String fingerprint, long updated, String vk) {
        return "rgba8-v1:" + updated + ":" + vk + ":" + fingerprint;
    }

    String run(String test) throws InterruptedException {
        if (!("kgsl".equals(test) || "vk".equals(test) || "ahb".equals(test)))
            throw new IllegalArgumentException();
        if (!binary.isFile() || !binary.canExecute()) return "not_packaged";
        Process child = null;
        try {
            child = new ProcessBuilder(binary.getAbsolutePath(), test).start();
            child.getOutputStream().close();
            if (!child.waitFor(5, TimeUnit.SECONDS)) return "timeout";
            if (child.exitValue() != 0) return "probe_failed";
            try (InputStream out = child.getInputStream()) {
                byte[] line = new byte[160];
                int n = 0, b;
                while ((b = out.read()) != -1) {
                    if (n == line.length) return "bad_output";
                    line[n++] = (byte)b;
                }
                if (n < 2 || line[n - 1] != '\n') return "bad_output";
                String value = new String(line, 0, n - 1, StandardCharsets.US_ASCII);
                return value.matches(test + "_[a-z0-9_.]+") ? value : "bad_output";
            }
        } catch (IOException | SecurityException failure) {
            return "unavailable";
        } finally {
            if (child != null) {
                if (child.isAlive()) child.destroyForcibly();
                try { child.getInputStream().close(); } catch (IOException ignored) {}
                try { child.getErrorStream().close(); } catch (IOException ignored) {}
            }
        }
    }
}
