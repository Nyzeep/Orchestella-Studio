package io.github.nyzeep.orchestella;

import android.os.Debug;
import android.system.Os;
import android.system.OsConstants;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Passive host/UML resource, frame-diversity, percentile, and digest helpers for
 * {@link W04DesktopAcceptanceProbe}. Never logs or stores sensitive payloads.
 */
final class W04ProcSampler {
    private static final String[] UML_PROC_MARKERS = {
        "libuml_kernel", "libuml_stub", "libuml_net", "libuml_passt"
    };

    private W04ProcSampler() {}

    record CpuSnapshot(long timestampNs, long appJiffies, long umlJiffies, int umlProcCount) {}

    record CpuDelta(double appCpuPct, double umlCpuPct, long wallMs, int umlProcCount) {}

    record MemorySnapshot(double appPssMb, double umlRssMb, double totalPssMb, int umlProcCount) {}

    record FrameDiversity(int uniqueColors, int sampledPixels, String sampleHash) {}

    static CpuSnapshot sampleCpu() {
        long nowNs = System.nanoTime();
        long appTicks = Math.max(0L, readProcCpuTicks(Path.of("/proc/self/stat")));
        long umlTicks = 0L;
        int umlCount = 0;
        Path proc = Path.of("/proc");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline = readCmdline(pidDir);
                if (cmdline == null || !matchesUmlProcess(cmdline)) continue;
                umlCount++;
                long ticks = readProcCpuTicks(pidDir.resolve("stat"));
                if (ticks > 0L) {
                    umlTicks += ticks;
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort /proc scan.
        }
        return new CpuSnapshot(nowNs, appTicks, umlTicks, umlCount);
    }

    static CpuDelta diffCpu(CpuSnapshot before, CpuSnapshot after) {
        long elapsedNs = Math.max(1L, after.timestampNs() - before.timestampNs());
        double elapsedSec = elapsedNs / 1_000_000_000.0;
        long clkTck = resolveClockTicksPerSecond();
        long appDeltaTicks = Math.max(0L, after.appJiffies() - before.appJiffies());
        long umlDeltaTicks = Math.max(0L, after.umlJiffies() - before.umlJiffies());
        double appPct = (appDeltaTicks / (double) clkTck) / elapsedSec * 100.0;
        double umlPct = (umlDeltaTicks / (double) clkTck) / elapsedSec * 100.0;
        return new CpuDelta(
                round2(appPct),
                round2(umlPct),
                elapsedNs / 1_000_000L,
                Math.max(before.umlProcCount(), after.umlProcCount()));
    }

    static MemorySnapshot sampleMemory() {
        Debug.MemoryInfo memInfo = new Debug.MemoryInfo();
        Debug.getMemoryInfo(memInfo);
        long appPssKb = memInfo.getTotalPss();
        if (appPssKb <= 0L) {
            appPssKb = Math.max(0L, Debug.getPss());
        }
        long umlRssKb = 0L;
        long umlPssKb = 0L;
        boolean hasUmlPss = false;
        int umlCount = 0;
        Path proc = Path.of("/proc");
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(proc)) {
            for (Path pidDir : entries) {
                String name = pidDir.getFileName().toString();
                if (!isNumericPid(name)) continue;
                String cmdline = readCmdline(pidDir);
                if (cmdline == null || !matchesUmlProcess(cmdline)) continue;
                umlCount++;
                long rss = readVmRssKb(pidDir.resolve("status"));
                if (rss > 0L) {
                    umlRssKb += rss;
                }
                long pss = readSmapsRollupPssKb(pidDir.resolve("smaps_rollup"));
                if (pss > 0L) {
                    umlPssKb += pss;
                    hasUmlPss = true;
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Best-effort /proc scan.
        }
        long effectiveUmlKb = hasUmlPss ? umlPssKb : umlRssKb;
        double appPssMb = round2(appPssKb / 1024.0);
        double umlRssMb = round2(umlRssKb / 1024.0);
        double totalPssMb = round2((appPssKb + effectiveUmlKb) / 1024.0);
        return new MemorySnapshot(appPssMb, umlRssMb, totalPssMb, umlCount);
    }

    static FrameDiversity inspectFrameDiversity(DisplayChannel.FrameData frame) {
        if (frame == null || !frame.acquireRead()) {
            return new FrameDiversity(0, 0, "");
        }
        try {
            return inspectMappedPixels(frame);
        } finally {
            frame.releaseRead();
        }
    }

    private static FrameDiversity inspectMappedPixels(DisplayChannel.FrameData frame) {
        ByteBuffer buffer = frame.asReadOnlyBuffer();
        int width = frame.width();
        int height = frame.height();
        int stride = frame.stride();
        int stepX = Math.max(1, width / 64);
        int stepY = Math.max(1, height / 64);
        Set<Integer> colors = new HashSet<>();
        int sampled = 0;
        MessageDigest digest = sha256Digest();
        byte[] px = new byte[4];
        int limit = buffer.remaining();
        for (int y = 0; y < height; y += stepY) {
            int rowBase = y * stride;
            for (int x = 0; x < width; x += stepX) {
                int off = rowBase + x * 4;
                if (off + 4 > limit) {
                    continue;
                }
                int b0 = buffer.get(off) & 0xFF;
                int b1 = buffer.get(off + 1) & 0xFF;
                int b2 = buffer.get(off + 2) & 0xFF;
                int rgb = (b0 << 16) | (b1 << 8) | b2;
                colors.add(rgb);
                px[0] = (byte) b0;
                px[1] = (byte) b1;
                px[2] = (byte) b2;
                px[3] = (byte) 0xFF;
                digest.update(px);
                sampled++;
            }
        }
        return new FrameDiversity(colors.size(), sampled, bytesToHex(digest.digest()));
    }

    static double percentile(double[] values, double quantile) {
        if (values == null || values.length == 0) {
            return 0.0;
        }
        double[] copy = Arrays.copyOf(values, values.length);
        Arrays.sort(copy);
        if (copy.length == 1) {
            return round2(copy[0]);
        }
        double rank = Math.max(0.0, Math.min(1.0, quantile)) * (copy.length - 1);
        int low = (int) Math.floor(rank);
        int high = (int) Math.ceil(rank);
        double weight = rank - low;
        double interpolated = copy[low] * (1.0 - weight) + copy[high] * weight;
        return round2(interpolated);
    }

    static String sha256Hex(String text) {
        return sha256Hex(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] data) {
        MessageDigest digest = sha256Digest();
        if (data != null && data.length > 0) {
            digest.update(data);
        }
        return bytesToHex(digest.digest());
    }

    static double round2(double value) {
        if (!Double.isFinite(value)) {
            return 0.0;
        }
        return Math.round(value * 100.0) / 100.0;
    }

    private static long resolveClockTicksPerSecond() {
        try {
            long tck = Os.sysconf(OsConstants._SC_CLK_TCK);
            if (tck > 0L) {
                return tck;
            }
        } catch (Throwable ignored) {
            // Fall back to standard Linux USER_HZ.
        }
        return 100L;
    }

    private static long readProcCpuTicks(Path statPath) {
        try {
            String raw = new String(Files.readAllBytes(statPath), StandardCharsets.US_ASCII);
            int closeParen = raw.lastIndexOf(')');
            if (closeParen < 0 || closeParen + 2 >= raw.length()) {
                return -1L;
            }
            String[] fields = raw.substring(closeParen + 2).trim().split("\\s+");
            // After ") ", field[0]=state(3), ... field[11]=utime(14), field[12]=stime(15).
            if (fields.length <= 12) {
                return -1L;
            }
            long utime = Long.parseLong(fields[11]);
            long stime = Long.parseLong(fields[12]);
            return Math.max(0L, utime) + Math.max(0L, stime);
        } catch (IOException | NumberFormatException | SecurityException ignored) {
            return -1L;
        }
    }

    private static String readCmdline(Path pidDir) {
        try {
            byte[] raw = Files.readAllBytes(pidDir.resolve("cmdline"));
            if (raw.length == 0) return null;
            return new String(raw, StandardCharsets.ISO_8859_1);
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static long readVmRssKb(Path statusPath) {
        try {
            List<String> lines = Files.readAllLines(statusPath, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.startsWith("VmRSS:")) {
                    return parseProcKb(line);
                }
            }
        } catch (IOException | SecurityException ignored) {
            // Process exited between reads.
        }
        return -1L;
    }

    private static long readSmapsRollupPssKb(Path rollupPath) {
        try {
            List<String> lines = Files.readAllLines(rollupPath, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.startsWith("Pss:")) {
                    return parseProcKb(line);
                }
            }
        } catch (IOException | SecurityException ignored) {
            // smaps_rollup may be restricted on some SELinux policies.
        }
        return -1L;
    }

    private static boolean isNumericPid(String name) {
        if (name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static boolean matchesUmlProcess(String cmdline) {
        for (String marker : UML_PROC_MARKERS) {
            if (cmdline.contains(marker)) return true;
        }
        return false;
    }

    private static long parseProcKb(String statusLine) {
        int colon = statusLine.indexOf(':');
        if (colon < 0) return -1L;
        int start = -1;
        int end = -1;
        for (int i = colon + 1; i < statusLine.length(); i++) {
            char c = statusLine.charAt(i);
            if (c >= '0' && c <= '9') {
                if (start < 0) start = i;
                end = i + 1;
            } else if (start >= 0) {
                break;
            }
        }
        if (start < 0) return -1L;
        try {
            return Long.parseLong(statusLine.substring(start, end));
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
