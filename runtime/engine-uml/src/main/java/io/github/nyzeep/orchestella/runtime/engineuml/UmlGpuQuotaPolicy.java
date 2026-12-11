package io.github.nyzeep.orchestella.runtime.engineuml;

import java.util.List;
import java.util.Objects;

/**
 * Configurable VRAM and object-handle quota policy guarding the Android host against GPU
 * backend OOM spikes (for example, heavy 3D scenes).
 */
public final class UmlGpuQuotaPolicy {
    public static final long MIB = 1024L * 1024L;
    public static final double DEFAULT_HOST_RAM_RATIO = 0.25d;
    public static final long MIN_VRAM_QUOTA_BYTES = 64L * MIB;
    public static final long DEFAULT_MAX_VRAM_QUOTA_BYTES = 1536L * MIB;
    public static final long MAX_CONFIGURABLE_VRAM_QUOTA_BYTES = 2048L * MIB;
    public static final long MIN_SINGLE_ALLOC_BYTES = 16L * MIB;
    public static final long DEFAULT_MAX_SINGLE_ALLOC_CAP_BYTES = 640L * MIB;
    public static final int DEFAULT_MAX_ALLOC_COUNT = 4096;
    public static final int MIN_MAX_ALLOC_COUNT = 64;
    public static final int MAX_MAX_ALLOC_COUNT = 16384;
    public static final int DEFAULT_MAX_HANDLES = 65536;
    public static final int MIN_MAX_HANDLES = 1024;
    public static final int MAX_MAX_HANDLES = 262144;

    public enum ViolationCode {
        NON_POSITIVE_QUOTA,
        BELOW_FLOOR,
        ABOVE_CEILING,
        OVERFLOW,
        INVALID_SINGLE_ALLOC,
        INVALID_ALLOC_COUNT,
        INVALID_HANDLES,
        INVALID_HOST_RAM
    }

    /** Thrown when a requested GPU resource quota violates policy bounds or overflows. */
    public static final class QuotaViolationException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private final ViolationCode code;

        public QuotaViolationException(ViolationCode code, String message) {
            super(message);
            this.code = Objects.requireNonNull(code, "code");
        }

        public ViolationCode code() {
            return code;
        }
    }

    private final long vramQuotaBytes;
    private final long maxSingleAllocBytes;
    private final int maxAllocCount;
    private final int maxHandles;

    private UmlGpuQuotaPolicy(
            long vramQuotaBytes, long maxSingleAllocBytes, int maxAllocCount, int maxHandles) {
        this.vramQuotaBytes = vramQuotaBytes;
        this.maxSingleAllocBytes = maxSingleAllocBytes;
        this.maxAllocCount = maxAllocCount;
        this.maxHandles = maxHandles;
    }

    /**
     * Computes a safe dynamic quota from host total and available RAM (in MiB) using
     * {@code min(totalRam * 0.25, availableRam * 0.25)} capped at {@code 1024 MiB}, without
     * {@code long} overflow.
     *
     * <p>Never clamps upward above 25% of available RAM: if the computed budget falls below the
     * {@code 64 MiB} minimum floor, throws {@link QuotaViolationException} with
     * {@link ViolationCode#BELOW_FLOOR}.
     */
    public static UmlGpuQuotaPolicy forHostRamMb(long totalHostRamMb, long availableHostRamMb) {
        if (totalHostRamMb <= 0L || availableHostRamMb < 0L) {
            throw new QuotaViolationException(
                    ViolationCode.INVALID_HOST_RAM,
                    "host RAM values invalid: totalMb="
                            + totalHostRamMb
                            + ", availMb="
                            + availableHostRamMb);
        }
        double byTotalMb = totalHostRamMb * DEFAULT_HOST_RAM_RATIO;
        double byAvailMb = availableHostRamMb * DEFAULT_HOST_RAM_RATIO;
        double targetMb = Math.floor(Math.min(byTotalMb, byAvailMb));
        long minMb = MIN_VRAM_QUOTA_BYTES / MIB;
        long maxMb = DEFAULT_MAX_VRAM_QUOTA_BYTES / MIB;
        if (targetMb < (double) minMb) {
            throw new QuotaViolationException(
                    ViolationCode.BELOW_FLOOR,
                    "25% host RAM budget ("
                            + (long) targetMb
                            + " MiB from total="
                            + totalHostRamMb
                            + " MiB, avail="
                            + availableHostRamMb
                            + " MiB) is below minimum VRAM floor ("
                            + minMb
                            + " MiB)");
        }
        long clampedMb = (long) Math.min((double) maxMb, targetMb);
        long vramBytes = clampedMb * MIB;
        long singleAlloc = defaultMaxSingleAllocBytes(vramBytes);
        return new UmlGpuQuotaPolicy(
                vramBytes, singleAlloc, DEFAULT_MAX_ALLOC_COUNT, DEFAULT_MAX_HANDLES);
    }

    /** Creates a validated policy from a VRAM quota expressed in MiB (overflow-safe). */
    public static UmlGpuQuotaPolicy ofVramMb(long vramQuotaMb) {
        if (vramQuotaMb <= 0L) {
            throw new QuotaViolationException(
                    ViolationCode.NON_POSITIVE_QUOTA,
                    "vramQuotaMb must be positive: " + vramQuotaMb);
        }
        final long vramBytes;
        try {
            vramBytes = Math.multiplyExact(vramQuotaMb, MIB);
        } catch (ArithmeticException overflow) {
            throw new QuotaViolationException(
                    ViolationCode.OVERFLOW,
                    "vramQuotaMb overflows 64-bit byte count: " + vramQuotaMb);
        }
        long singleAlloc = defaultMaxSingleAllocBytes(vramBytes);
        return of(vramBytes, singleAlloc, DEFAULT_MAX_ALLOC_COUNT, DEFAULT_MAX_HANDLES);
    }

    /** Creates a validated policy up to the configurable hard ceiling ({@value #MAX_CONFIGURABLE_VRAM_QUOTA_BYTES} bytes). */
    public static UmlGpuQuotaPolicy of(
            long vramQuotaBytes, long maxSingleAllocBytes, int maxAllocCount, int maxHandles) {
        return of(
                vramQuotaBytes,
                maxSingleAllocBytes,
                maxAllocCount,
                maxHandles,
                MAX_CONFIGURABLE_VRAM_QUOTA_BYTES);
    }

    /** Creates a validated policy bounded by an explicit {@code ceilingBytes} (<= 2048 MiB). */
    public static UmlGpuQuotaPolicy of(
            long vramQuotaBytes,
            long maxSingleAllocBytes,
            int maxAllocCount,
            int maxHandles,
            long ceilingBytes) {
        if (ceilingBytes <= 0L || ceilingBytes > MAX_CONFIGURABLE_VRAM_QUOTA_BYTES) {
            throw new QuotaViolationException(
                    ViolationCode.ABOVE_CEILING,
                    "policy ceiling must be within (0, "
                            + MAX_CONFIGURABLE_VRAM_QUOTA_BYTES
                            + "]: "
                            + ceilingBytes);
        }
        if (vramQuotaBytes <= 0L) {
            throw new QuotaViolationException(
                    ViolationCode.NON_POSITIVE_QUOTA,
                    "vramQuotaBytes must be positive: " + vramQuotaBytes);
        }
        if (vramQuotaBytes < MIN_VRAM_QUOTA_BYTES) {
            throw new QuotaViolationException(
                    ViolationCode.BELOW_FLOOR,
                    "vramQuotaBytes below minimum floor ("
                            + MIN_VRAM_QUOTA_BYTES
                            + "): "
                            + vramQuotaBytes);
        }
        if (vramQuotaBytes > ceilingBytes) {
            throw new QuotaViolationException(
                    ViolationCode.ABOVE_CEILING,
                    "vramQuotaBytes exceeds policy ceiling ("
                            + ceilingBytes
                            + "): "
                            + vramQuotaBytes);
        }
        if (maxSingleAllocBytes < MIN_SINGLE_ALLOC_BYTES
                || maxSingleAllocBytes > vramQuotaBytes) {
            throw new QuotaViolationException(
                    ViolationCode.INVALID_SINGLE_ALLOC,
                    "maxSingleAllocBytes must be within ["
                            + MIN_SINGLE_ALLOC_BYTES
                            + ", "
                            + vramQuotaBytes
                            + "]: "
                            + maxSingleAllocBytes);
        }
        if (maxAllocCount < MIN_MAX_ALLOC_COUNT || maxAllocCount > MAX_MAX_ALLOC_COUNT) {
            throw new QuotaViolationException(
                    ViolationCode.INVALID_ALLOC_COUNT,
                    "maxAllocCount must be within ["
                            + MIN_MAX_ALLOC_COUNT
                            + ", "
                            + MAX_MAX_ALLOC_COUNT
                            + "]: "
                            + maxAllocCount);
        }
        if (maxHandles < MIN_MAX_HANDLES || maxHandles > MAX_MAX_HANDLES) {
            throw new QuotaViolationException(
                    ViolationCode.INVALID_HANDLES,
                    "maxHandles must be within ["
                            + MIN_MAX_HANDLES
                            + ", "
                            + MAX_MAX_HANDLES
                            + "]: "
                            + maxHandles);
        }
        return new UmlGpuQuotaPolicy(vramQuotaBytes, maxSingleAllocBytes, maxAllocCount, maxHandles);
    }

    public static long defaultMaxSingleAllocBytes(long vramQuotaBytes) {
        if (vramQuotaBytes >= 1024L * MIB) {
            return Math.min((vramQuotaBytes * 5L) / 8L, DEFAULT_MAX_SINGLE_ALLOC_CAP_BYTES);
        }
        return Math.min(vramQuotaBytes / 2L, DEFAULT_MAX_SINGLE_ALLOC_CAP_BYTES);
    }

    /** Validates that this policy does not exceed {@code ceilingBytes}. */
    public void validateAgainstCeiling(long ceilingBytes) {
        if (ceilingBytes <= 0L || vramQuotaBytes > ceilingBytes) {
            throw new QuotaViolationException(
                    ViolationCode.ABOVE_CEILING,
                    "vramQuotaBytes ("
                            + vramQuotaBytes
                            + ") exceeds allowed ceiling ("
                            + ceilingBytes
                            + ")");
        }
    }

    public long vramQuotaBytes() {
        return vramQuotaBytes;
    }

    public long maxSingleAllocBytes() {
        return maxSingleAllocBytes;
    }

    public int maxAllocCount() {
        return maxAllocCount;
    }

    public int maxHandles() {
        return maxHandles;
    }

    /** Returns exact CLI flags consumed by {@code libuml_vk_host.so}. */
    public List<String> toCliArgs() {
        return List.of(
                "--quota-bytes",
                Long.toString(vramQuotaBytes),
                "--max-single-alloc-bytes",
                Long.toString(maxSingleAllocBytes),
                "--max-alloc-count",
                Integer.toString(maxAllocCount),
                "--max-handles",
                Integer.toString(maxHandles));
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof UmlGpuQuotaPolicy other)) {
            return false;
        }
        return vramQuotaBytes == other.vramQuotaBytes
                && maxSingleAllocBytes == other.maxSingleAllocBytes
                && maxAllocCount == other.maxAllocCount
                && maxHandles == other.maxHandles;
    }

    @Override
    public int hashCode() {
        return Objects.hash(vramQuotaBytes, maxSingleAllocBytes, maxAllocCount, maxHandles);
    }

    @Override
    public String toString() {
        return "UmlGpuQuotaPolicy{vramQuotaBytes="
                + vramQuotaBytes
                + ", maxSingleAllocBytes="
                + maxSingleAllocBytes
                + ", maxAllocCount="
                + maxAllocCount
                + ", maxHandles="
                + maxHandles
                + '}';
    }
}
