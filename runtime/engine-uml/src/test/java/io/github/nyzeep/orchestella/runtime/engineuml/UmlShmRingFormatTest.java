package io.github.nyzeep.orchestella.runtime.engineuml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public final class UmlShmRingFormatTest {
    private static final String GEN_A = "01234567".repeat(4);
    private static final String GEN_B = "fedcba98".repeat(4);
    private static final int TEST_SLOT_STRIDE = 65_536;
    private static final int TEST_RING_SIZE = UmlShmRingFormat.SLOTS_BASE_OFFSET + 3 * TEST_SLOT_STRIDE;

    @Test
    public void exposesExactAbiConstantsMatchingCCapturer() {
        assertEquals(0x4D485355, UmlShmRingFormat.MAGIC);
        assertEquals(1, UmlShmRingFormat.VERSION);
        assertEquals(2, UmlShmRingFormat.MIN_SLOT_COUNT);
        assertEquals(3, UmlShmRingFormat.MAX_SLOT_COUNT);
        assertEquals(3, UmlShmRingFormat.DEFAULT_SLOT_COUNT);
        assertEquals(16_777_216, UmlShmRingFormat.DEFAULT_SLOT_STRIDE_BYTES);
        assertEquals(4096, UmlShmRingFormat.SLOTS_BASE_OFFSET);
        assertEquals(50_335_744L, UmlShmRingFormat.DEFAULT_RING_FILE_SIZE_BYTES);
        assertEquals(16, UmlShmRingFormat.MAX_DAMAGE_HISTORY);
        assertEquals(4, UmlShmRingFormat.MAX_SLOT_RECTS);
        assertEquals(0x000, UmlShmRingFormat.GLOBAL_HEADER_OFFSET);
        assertEquals(0x080, UmlShmRingFormat.SLOT_HEADER_BASE_OFFSET);
        assertEquals(0x080, UmlShmRingFormat.SLOT_HEADER_SIZE_BYTES);
        assertEquals(0x200, UmlShmRingFormat.DAMAGE_HISTORY_BASE_OFFSET);
        assertEquals(32, UmlShmRingFormat.DAMAGE_HISTORY_ENTRY_SIZE_BYTES);
        assertEquals(DisplayChannel.FrameData.FORMAT_RGBA_8888, UmlShmRingFormat.FORMAT_RGBA_8888);
    }

    @Test
    public void parsesValidGlobalAndSlotHeadersAndComputesPayloadOffset() {
        ByteBuffer ring = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        writeSlotHeader(
                ring, 1, 4L, 10L, 99_000L,
                64, 32, 256, 1, 2, 0,
                10, 5, 30, 20,
                new int[][] {{10, 5, 10, 10}, {20, 15, 20, 10}});

        UmlShmRingFormat.ShmMemoryView view = UmlShmRingFormat.ShmMemoryView.fromByteBuffer(ring);
        UmlShmRingFormat.GlobalHeader global =
                UmlShmRingFormat.parseAndValidateGlobalHeader(view, GEN_A);

        assertEquals(3, global.slotCount());
        assertEquals(TEST_SLOT_STRIDE, global.slotStrideBytes());
        assertEquals(4096, global.slotsBaseOffset());
        assertEquals(16, global.maxDamageHistory());
        assertEquals(GEN_A, global.generation());

        UmlShmRingFormat.SlotHeader slot =
                UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 1);
        assertEquals(1, slot.slotIndex());
        assertEquals(4L, slot.writeSeq());
        assertEquals(10L, slot.frameSeq());
        assertEquals(99_000L, slot.publishNs());
        assertEquals(64, slot.width());
        assertEquals(32, slot.height());
        assertEquals(256, slot.stride());
        assertEquals(1, slot.format());
        assertEquals(2, slot.damageCount());
        assertFalse(slot.isFullFrame());
        assertEquals(new UmlShmRingFormat.DirtyRect(10, 5, 30, 20), slot.unionDirty());
        assertEquals(2, slot.rects().size());
        assertEquals(new UmlShmRingFormat.DirtyRect(10, 5, 10, 10), slot.rects().get(0));
        assertEquals(new UmlShmRingFormat.DirtyRect(20, 15, 20, 10), slot.rects().get(1));

        assertEquals(4096L + TEST_SLOT_STRIDE, UmlShmRingFormat.slotPayloadOffset(global, 1));
    }

    @Test
    public void rejectsBadMagicVersionSlotCountGenerationAndMismatchFailClosed() {
        ByteBuffer badMagic = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        badMagic.putInt(0x00, 0x12345678);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(badMagic), GEN_A));

        ByteBuffer badVersion = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        badVersion.putInt(0x04, 2);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(badVersion), GEN_A));

        for (int badSlots : new int[] {0, 1, 4, -1}) {
            ByteBuffer ring = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
            ring.putInt(0x08, badSlots);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                            UmlShmRingFormat.ShmMemoryView.fromByteBuffer(ring), GEN_A));
        }

        // Bad latest_slot_index
        ByteBuffer badSlotIdx = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        badSlotIdx.putInt(0x20, 3);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(badSlotIdx), GEN_A));

        // Bad generation format (uppercase / non-hex)
        ByteBuffer badGen = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        badGen.position(0x38);
        badGen.put("ABCDEF01".repeat(4).getBytes(StandardCharsets.US_ASCII));
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(badGen), null));

        // Generation mismatch
        ByteBuffer validRing = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(validRing), GEN_B));

        // Truncated mapping capacity
        ByteBuffer tooSmall = ByteBuffer.allocateDirect(4096 + TEST_SLOT_STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        writeGlobalHeader(tooSmall, 3, TEST_SLOT_STRIDE, 4096, 16, 0, 0, 0, 0, 0, 0, 0, GEN_A, 0);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateGlobalHeader(
                        UmlShmRingFormat.ShmMemoryView.fromByteBuffer(tooSmall), GEN_A));
    }

    @Test
    public void rejectsSlotOobNegativeOverflowFormatStrideAndBudgetViolations() {
        ByteBuffer ring = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        UmlShmRingFormat.ShmMemoryView view = UmlShmRingFormat.ShmMemoryView.fromByteBuffer(ring);
        UmlShmRingFormat.GlobalHeader global =
                UmlShmRingFormat.parseAndValidateGlobalHeader(view, GEN_A);

        // Uncommitted / odd write_seq
        writeSlotHeader(ring, 0, 0L, 1L, 1L, 16, 16, 64, 1, 0, 1, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        writeSlotHeader(ring, 0, 3L, 1L, 1L, 16, 16, 64, 1, 0, 1, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        // Non-RGBA8888 format
        writeSlotHeader(ring, 0, 2L, 1L, 1L, 16, 16, 64, 2, 0, 1, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        // Out-of-budget width/height (exceeds 4096 or 4_194_304 pixels)
        writeSlotHeader(ring, 0, 2L, 1L, 1L, 4097, 1, 4097 * 4, 1, 0, 1, 0, 0, 4097, 1, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        writeSlotHeader(ring, 0, 2L, 1L, 1L, 4096, 2048, 4096 * 4, 1, 0, 1, 0, 0, 4096, 2048, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        // Exceeds slot_stride_bytes (65536): 256x256*4 = 262144 > 65536
        writeSlotHeader(ring, 0, 2L, 1L, 1L, 256, 256, 1024, 1, 0, 1, 0, 0, 256, 256, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        // Stride smaller than width*4 or non-multiple of 4
        writeSlotHeader(ring, 0, 2L, 1L, 1L, 16, 16, 60, 1, 0, 1, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        writeSlotHeader(ring, 0, 2L, 1L, 1L, 16, 16, 66, 1, 0, 1, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        // Negative, zero, OOB, and int32-overflow union dirty rects
        int[][] badDirtyRects = {
            {-1, 0, 8, 8},
            {0, -1, 8, 8},
            {0, 0, 0, 8},
            {0, 0, 8, 0},
            {10, 0, 8, 8},
            {0, 10, 8, 8},
            {Integer.MAX_VALUE, 0, 2, 8},
            {0, Integer.MAX_VALUE, 8, 2},
        };
        for (int[] rect : badDirtyRects) {
            writeSlotHeader(
                    ring, 0, 2L, 1L, 1L, 16, 16, 64, 1, 0, 0,
                    rect[0], rect[1], rect[2], rect[3], new int[0][]);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));
        }

        // damage_count > 4 or sub-rect OOB
        writeSlotHeader(ring, 0, 2L, 1L, 1L, 16, 16, 64, 1, 5, 0, 0, 0, 16, 16, new int[0][]);
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));

        writeSlotHeader(
                ring, 0, 2L, 1L, 1L, 16, 16, 64, 1, 1, 0,
                0, 0, 16, 16, new int[][] {{12, 0, 8, 8}});
        assertThrows(
                IllegalArgumentException.class,
                () -> UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 0));
    }

    @Test
    public void mergesDamageHistoryForSmallGapsAndFallsBackToFullFrameOtherwise() {
        ByteBuffer ring = createValidRing(3, TEST_SLOT_STRIDE, GEN_A);
        UmlShmRingFormat.ShmMemoryView view = UmlShmRingFormat.ShmMemoryView.fromByteBuffer(ring);
        UmlShmRingFormat.GlobalHeader global =
                UmlShmRingFormat.parseAndValidateGlobalHeader(view, GEN_A);

        // Populate damage history for frames 11, 12, 13 (100x80)
        writeDamageHistory(ring, 11L, 100, 80, 10, 10, 10, 10); // [10..20, 10..20]
        writeDamageHistory(ring, 12L, 100, 80, 50, 20, 15, 25); // [50..65, 20..45]
        writeDamageHistory(ring, 13L, 100, 80, 5, 60, 20, 10);  // [5..25, 60..70]

        writeSlotHeader(
                ring, 2, 6L, 13L, 500L,
                100, 80, 400, 1, 1, 0,
                5, 60, 20, 10, new int[][] {{5, 60, 20, 10}});
        UmlShmRingFormat.SlotHeader slot13 =
                UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 2);

        // Gap = 3 (10 -> 13): merges 11, 12, 13 -> x:[5..65]=60, y:[10..70]=60
        assertEquals(
                new UmlShmRingFormat.DirtyRect(5, 10, 60, 60),
                UmlShmRingFormat.mergeDirtyRects(ring, 10L, slot13));

        // Gap = 1 (12 -> 13): uses slot13 union directly
        assertEquals(
                new UmlShmRingFormat.DirtyRect(5, 60, 20, 10),
                UmlShmRingFormat.mergeDirtyRects(ring, 12L, slot13));

        // First frame (lastPresentedSeq == 0): full frame
        assertEquals(
                new UmlShmRingFormat.DirtyRect(0, 0, 100, 80),
                UmlShmRingFormat.mergeDirtyRects(ring, 0L, slot13));

        // Gap > 16: full frame
        writeSlotHeader(
                ring, 2, 8L, 30L, 600L,
                100, 80, 400, 1, 1, 0,
                5, 60, 20, 10, new int[][] {{5, 60, 20, 10}});
        UmlShmRingFormat.SlotHeader slot30 =
                UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 2);
        assertEquals(
                new UmlShmRingFormat.DirtyRect(0, 0, 100, 80),
                UmlShmRingFormat.mergeDirtyRects(ring, 13L, slot30));

        // Dimension mismatch in intermediate history entry -> full frame
        writeDamageHistory(ring, 12L, 120, 80, 50, 20, 15, 25);
        assertEquals(
                new UmlShmRingFormat.DirtyRect(0, 0, 100, 80),
                UmlShmRingFormat.mergeDirtyRects(ring, 10L, slot13));

        // FULL_FRAME flag set on slot -> full frame even for gap == 1
        writeSlotHeader(
                ring, 2, 10L, 13L, 500L,
                100, 80, 400, 1, 1, UmlShmRingFormat.SLOT_FLAG_FULL_FRAME,
                5, 60, 20, 10, new int[][] {{5, 60, 20, 10}});
        UmlShmRingFormat.SlotHeader fullSlot =
                UmlShmRingFormat.parseAndValidateSlotHeader(view, global, 2);
        assertTrue(fullSlot.isFullFrame());
        assertEquals(
                new UmlShmRingFormat.DirtyRect(0, 0, 100, 80),
                UmlShmRingFormat.mergeDirtyRects(ring, 12L, fullSlot));
    }

    private static ByteBuffer createValidRing(int slotCount, int slotStride, String generation) {
        ByteBuffer buf = ByteBuffer.allocateDirect(TEST_RING_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        writeGlobalHeader(
                buf, slotCount, slotStride, UmlShmRingFormat.SLOTS_BASE_OFFSET,
                UmlShmRingFormat.MAX_DAMAGE_HISTORY, 0L, 0, 0, 0, 0, 0, 0, generation, 0L);
        return buf;
    }

    private static void writeGlobalHeader(
            ByteBuffer buf,
            int slotCount,
            int slotStride,
            int slotsBase,
            int maxDamageHistory,
            long latestSeq,
            int latestSlot,
            int width,
            int height,
            int stride,
            int format,
            int flags,
            String generation,
            long publishNs) {
        buf.putInt(0x00, UmlShmRingFormat.MAGIC);
        buf.putInt(0x04, UmlShmRingFormat.VERSION);
        buf.putInt(0x08, slotCount);
        buf.putInt(0x0C, slotStride);
        buf.putInt(0x10, slotsBase);
        buf.putInt(0x14, maxDamageHistory);
        buf.putLong(0x18, latestSeq);
        buf.putInt(0x20, latestSlot);
        buf.putInt(0x24, width);
        buf.putInt(0x28, height);
        buf.putInt(0x2C, stride);
        buf.putInt(0x30, format);
        buf.putInt(0x34, flags);
        byte[] genBytes = generation.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 32; i++) {
            buf.put(0x38 + i, i < genBytes.length ? genBytes[i] : 0);
        }
        buf.putLong(0x58, publishNs);
    }

    private static void writeSlotHeader(
            ByteBuffer buf,
            int slotIndex,
            long writeSeq,
            long frameSeq,
            long publishNs,
            int width,
            int height,
            int stride,
            int format,
            int damageCount,
            int flags,
            int ux,
            int uy,
            int uw,
            int uh,
            int[][] rects) {
        int base = UmlShmRingFormat.slotHeaderOffset(slotIndex);
        buf.putLong(base + 0x00, writeSeq);
        buf.putLong(base + 0x08, frameSeq);
        buf.putLong(base + 0x10, publishNs);
        buf.putInt(base + 0x18, width);
        buf.putInt(base + 0x1C, height);
        buf.putInt(base + 0x20, stride);
        buf.putInt(base + 0x24, format);
        buf.putInt(base + 0x28, damageCount);
        buf.putInt(base + 0x2C, flags);
        buf.putInt(base + 0x30, ux);
        buf.putInt(base + 0x34, uy);
        buf.putInt(base + 0x38, uw);
        buf.putInt(base + 0x3C, uh);
        for (int i = 0; i < 4; i++) {
            int rectBase = base + 0x40 + i * 16;
            if (i < rects.length) {
                buf.putInt(rectBase, rects[i][0]);
                buf.putInt(rectBase + 4, rects[i][1]);
                buf.putInt(rectBase + 8, rects[i][2]);
                buf.putInt(rectBase + 12, rects[i][3]);
            } else {
                buf.putInt(rectBase, 0);
                buf.putInt(rectBase + 4, 0);
                buf.putInt(rectBase + 8, 0);
                buf.putInt(rectBase + 12, 0);
            }
        }
    }

    private static void writeDamageHistory(
            ByteBuffer buf,
            long frameSeq,
            int width,
            int height,
            int dx,
            int dy,
            int dw,
            int dh) {
        int idx = (int) (frameSeq & 15L);
        int base = UmlShmRingFormat.DAMAGE_HISTORY_BASE_OFFSET
                + idx * UmlShmRingFormat.DAMAGE_HISTORY_ENTRY_SIZE_BYTES;
        buf.putLong(base + 0x00, frameSeq);
        buf.putInt(base + 0x08, width);
        buf.putInt(base + 0x0C, height);
        buf.putInt(base + 0x10, dx);
        buf.putInt(base + 0x14, dy);
        buf.putInt(base + 0x18, dw);
        buf.putInt(base + 0x1C, dh);
    }
}
