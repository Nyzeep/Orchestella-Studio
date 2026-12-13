package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.List;
import org.junit.Test;

public final class UmlGpuQuotaPolicyTest {
    private static final long MIB = 1024L * 1024L;

    @Test
    public void computesDynamicQuotaStrictlyWithinTwentyFivePercentOfTotalAndAvailableRam() {
        // 8 GiB total, 4 GiB avail -> min(2048, 1024) = 1024 MiB; single alloc = 640 MiB (5/8 cap for EEVEE Next shadow pool)
        UmlGpuQuotaPolicy highRam = UmlGpuQuotaPolicy.forHostRamMb(8192L, 4096L);
        assertEquals(1024L * MIB, highRam.vramQuotaBytes());
        assertEquals(640L * MIB, highRam.maxSingleAllocBytes());
        assertEquals(4096, highRam.maxAllocCount());
        assertEquals(65536, highRam.maxHandles());

        // 16 GiB total, 8 GiB avail -> min(4096, 2048) capped at 1536 MiB; single alloc = 640 MiB
        UmlGpuQuotaPolicy flagshipRam = UmlGpuQuotaPolicy.forHostRamMb(16384L, 8192L);
        assertEquals(1536L * MIB, flagshipRam.vramQuotaBytes());
        assertEquals(640L * MIB, flagshipRam.maxSingleAllocBytes());

        // 4 GiB total, 1 GiB avail -> min(1024, 256) = 256 MiB (strict <=25% avail); single alloc = 128 MiB
        UmlGpuQuotaPolicy midRam = UmlGpuQuotaPolicy.forHostRamMb(4096L, 1024L);
        assertEquals(256L * MIB, midRam.vramQuotaBytes());
        assertEquals(128L * MIB, midRam.maxSingleAllocBytes());

        // 3 GiB total, 2 GiB avail -> min(768, 512) = 512 MiB; single alloc = min(256, 256) = 256 MiB
        UmlGpuQuotaPolicy threeGig = UmlGpuQuotaPolicy.forHostRamMb(3072L, 2048L);
        assertEquals(512L * MIB, threeGig.vramQuotaBytes());
        assertEquals(256L * MIB, threeGig.maxSingleAllocBytes());

        // Exact lower boundary: 256 MiB available -> 25% = 64 MiB floor; single alloc = 32 MiB
        UmlGpuQuotaPolicy floorBoundary = UmlGpuQuotaPolicy.forHostRamMb(2048L, 256L);
        assertEquals(64L * MIB, floorBoundary.vramQuotaBytes());
        assertEquals(32L * MIB, floorBoundary.maxSingleAllocBytes());

        // Huge host RAM values must never overflow long
        UmlGpuQuotaPolicy hugeRam = UmlGpuQuotaPolicy.forHostRamMb(Long.MAX_VALUE, Long.MAX_VALUE);
        assertEquals(1536L * MIB, hugeRam.vramQuotaBytes());
        assertEquals(640L * MIB, hugeRam.maxSingleAllocBytes());
    }

    @Test
    public void refusesLowAvailableHostRamInsteadOfExceedingTwentyFivePercentCap() {
        UmlGpuQuotaPolicy.QuotaViolationException justBelowFloor =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.forHostRamMb(4096L, 255L));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.BELOW_FLOOR, justBelowFloor.code());

        UmlGpuQuotaPolicy.QuotaViolationException veryLowAvail =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.forHostRamMb(2048L, 64L));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.BELOW_FLOOR, veryLowAvail.code());
    }

    @Test
    public void supportsConfigurableQuotaUpToHardCeilingAndFormatsCliArgs() {
        UmlGpuQuotaPolicy policy =
                UmlGpuQuotaPolicy.of(2048L * MIB, 256L * MIB, 8192, 131072);

        assertEquals(2048L * MIB, policy.vramQuotaBytes());
        assertEquals(256L * MIB, policy.maxSingleAllocBytes());
        assertEquals(8192, policy.maxAllocCount());
        assertEquals(131072, policy.maxHandles());
        assertEquals(
                List.of(
                        "--quota-bytes",
                        Long.toString(2048L * MIB),
                        "--max-single-alloc-bytes",
                        Long.toString(256L * MIB),
                        "--max-alloc-count",
                        "8192",
                        "--max-handles",
                        "131072"),
                policy.toCliArgs());
    }

    @Test
    public void rejectsQuotaViolationsOverflowAndInvalidBounds() {
        UmlGpuQuotaPolicy.QuotaViolationException zero =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(0L, 16L * MIB, 4096, 65536));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.NON_POSITIVE_QUOTA, zero.code());

        UmlGpuQuotaPolicy.QuotaViolationException belowFloor =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(32L * MIB, 16L * MIB, 4096, 65536));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.BELOW_FLOOR, belowFloor.code());

        UmlGpuQuotaPolicy.QuotaViolationException aboveCeiling =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(2049L * MIB, 256L * MIB, 4096, 65536));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.ABOVE_CEILING, aboveCeiling.code());

        UmlGpuQuotaPolicy.QuotaViolationException overflow =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.ofVramMb(Long.MAX_VALUE));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.OVERFLOW, overflow.code());

        UmlGpuQuotaPolicy.QuotaViolationException singleExceedsTotal =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(64L * MIB, 65L * MIB, 4096, 65536));
        assertEquals(
                UmlGpuQuotaPolicy.ViolationCode.INVALID_SINGLE_ALLOC, singleExceedsTotal.code());

        UmlGpuQuotaPolicy.QuotaViolationException singleTooSmall =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(64L * MIB, 8L * MIB, 4096, 65536));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.INVALID_SINGLE_ALLOC, singleTooSmall.code());

        UmlGpuQuotaPolicy.QuotaViolationException badAllocCount =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(256L * MIB, 64L * MIB, 32, 65536));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.INVALID_ALLOC_COUNT, badAllocCount.code());

        UmlGpuQuotaPolicy.QuotaViolationException badHandles =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.of(256L * MIB, 64L * MIB, 4096, 300000));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.INVALID_HANDLES, badHandles.code());

        UmlGpuQuotaPolicy.QuotaViolationException badHostRam =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> UmlGpuQuotaPolicy.forHostRamMb(0L, 1024L));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.INVALID_HOST_RAM, badHostRam.code());
    }

    @Test
    public void enforcesCustomPolicyCeilingCheck() {
        UmlGpuQuotaPolicy policy = UmlGpuQuotaPolicy.ofVramMb(1536L);
        UmlGpuQuotaPolicy.QuotaViolationException ex =
                assertThrows(
                        UmlGpuQuotaPolicy.QuotaViolationException.class,
                        () -> policy.validateAgainstCeiling(1024L * MIB));
        assertEquals(UmlGpuQuotaPolicy.ViolationCode.ABOVE_CEILING, ex.code());
    }
}
