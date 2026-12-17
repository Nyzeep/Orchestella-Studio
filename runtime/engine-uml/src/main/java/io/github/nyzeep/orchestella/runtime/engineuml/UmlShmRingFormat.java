package io.github.nyzeep.orchestella.runtime.engineuml;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Binary ABI contract and fail-closed parser/validator for the {@code USHM} v1 little-endian
 * shared-memory display ring shared between the guest C capturer and host
 * {@link UmlShmDisplayChannel}.
 */
public final class UmlShmRingFormat {
    public static final int MAGIC = 0x4D485355; // "USHM" little-endian
    public static final int VERSION = 1;
    public static final int MIN_SLOT_COUNT = 2;
    public static final int MAX_SLOT_COUNT = 3;
    public static final int DEFAULT_SLOT_COUNT = 3;
    public static final int DEFAULT_SLOT_STRIDE_BYTES = 16_777_216;
    public static final int SLOTS_BASE_OFFSET = 4096;
    public static final long DEFAULT_RING_FILE_SIZE_BYTES =
            SLOTS_BASE_OFFSET + (long) DEFAULT_SLOT_COUNT * DEFAULT_SLOT_STRIDE_BYTES;

    public static final int MAX_DAMAGE_HISTORY = 16;
    public static final int MAX_SLOT_RECTS = 4;
    public static final int GENERATION_LENGTH = 32;
    public static final int FORMAT_RGBA_8888 = DisplayChannel.FrameData.FORMAT_RGBA_8888;
    public static final int GLOBAL_FLAG_SLOT_GENERATIONS = 1;
    public static final int SLOT_FLAG_FULL_FRAME = 1;

    public static final int GLOBAL_HEADER_OFFSET = 0x000;
    public static final int GLOBAL_HEADER_SIZE_BYTES = 128;
    public static final int SLOT_HEADER_BASE_OFFSET = 0x080;
    public static final int SLOT_HEADER_SIZE_BYTES = 0x080;
    public static final int DAMAGE_HISTORY_BASE_OFFSET = 0x200;
    public static final int DAMAGE_HISTORY_ENTRY_SIZE_BYTES = 32;
    public static final int DAMAGE_HISTORY_END_OFFSET =
            DAMAGE_HISTORY_BASE_OFFSET + MAX_DAMAGE_HISTORY * DAMAGE_HISTORY_ENTRY_SIZE_BYTES;
    public static final int SLOT_GENERATION_BASE_OFFSET = DAMAGE_HISTORY_END_OFFSET;

    // Global header offsets
    public static final int OFF_GLOBAL_MAGIC = 0x00;
    public static final int OFF_GLOBAL_VERSION = 0x04;
    public static final int OFF_GLOBAL_SLOT_COUNT = 0x08;
    public static final int OFF_GLOBAL_SLOT_STRIDE_BYTES = 0x0C;
    public static final int OFF_GLOBAL_SLOTS_BASE_OFFSET = 0x10;
    public static final int OFF_GLOBAL_MAX_DAMAGE_HISTORY = 0x14;
    public static final int OFF_GLOBAL_LATEST_FRAME_SEQ = 0x18;
    public static final int OFF_GLOBAL_LATEST_SLOT_INDEX = 0x20;
    public static final int OFF_GLOBAL_ACTIVE_WIDTH = 0x24;
    public static final int OFF_GLOBAL_ACTIVE_HEIGHT = 0x28;
    public static final int OFF_GLOBAL_ACTIVE_STRIDE = 0x2C;
    public static final int OFF_GLOBAL_ACTIVE_FORMAT = 0x30;
    public static final int OFF_GLOBAL_FLAGS = 0x34;
    public static final int OFF_GLOBAL_GENERATION = 0x38;
    public static final int OFF_GLOBAL_LATEST_PUBLISH_NS = 0x58;

    // Per-slot header field offsets (relative to slotHeaderOffset(slotIndex))
    public static final int OFF_SLOT_WRITE_SEQ = 0x00;
    public static final int OFF_SLOT_FRAME_SEQ = 0x08;
    public static final int OFF_SLOT_PUBLISH_NS = 0x10;
    public static final int OFF_SLOT_WIDTH = 0x18;
    public static final int OFF_SLOT_HEIGHT = 0x1C;
    public static final int OFF_SLOT_STRIDE = 0x20;
    public static final int OFF_SLOT_FORMAT = 0x24;
    public static final int OFF_SLOT_DAMAGE_COUNT = 0x28;
    public static final int OFF_SLOT_FLAGS = 0x2C;
    public static final int OFF_SLOT_UNION_DIRTY_X = 0x30;
    public static final int OFF_SLOT_UNION_DIRTY_Y = 0x34;
    public static final int OFF_SLOT_UNION_DIRTY_W = 0x38;
    public static final int OFF_SLOT_UNION_DIRTY_H = 0x3C;
    public static final int OFF_SLOT_RECTS = 0x40;

    // Damage history entry offsets (relative to damageHistoryEntryOffset(frameSeq))
    public static final int OFF_HIST_FRAME_SEQ = 0x00;
    public static final int OFF_HIST_WIDTH = 0x08;
    public static final int OFF_HIST_HEIGHT = 0x0C;
    public static final int OFF_HIST_DIRTY_X = 0x10;
    public static final int OFF_HIST_DIRTY_Y = 0x14;
    public static final int OFF_HIST_DIRTY_W = 0x18;
    public static final int OFF_HIST_DIRTY_H = 0x1C;

    // API-1 full memory barrier: AtomicInteger.getAndAdd(0) executes an acquire+release atomic
    // RMW (dmb ish on ARM64), strictly stronger than VarHandle.acquireFence() and compatible with
    // Android API 26-32 where VarHandle is unavailable.
    private static final AtomicInteger MEMORY_FENCE = new AtomicInteger();

    private static void acquireFence() {
        MEMORY_FENCE.getAndAdd(0);
    }

    private UmlShmRingFormat() {}

    /** Atomic little-endian read seam over mapped SHM metadata. */
    public interface ShmMemoryView {
        long capacity();

        int loadAcquireInt(int offset);

        long loadAcquireLong(int offset);

        void copyBytes(int offset, byte[] dest, int destOffset, int length);

        /** Adapts any {@link ByteBuffer} as a little-endian acquire-ordered read view. */
        static ShmMemoryView fromByteBuffer(ByteBuffer buffer) {
            Objects.requireNonNull(buffer, "buffer");
            ByteBuffer le = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            return new ShmMemoryView() {
                @Override
                public long capacity() {
                    return le.capacity();
                }

                @Override
                public int loadAcquireInt(int offset) {
                    int value = le.getInt(offset);
                    UmlShmRingFormat.acquireFence();
                    return value;
                }

                @Override
                public long loadAcquireLong(int offset) {
                    long value = le.getLong(offset);
                    UmlShmRingFormat.acquireFence();
                    return value;
                }

                @Override
                public void copyBytes(int offset, byte[] dest, int destOffset, int length) {
                    for (int i = 0; i < length; i++) {
                        dest[destOffset + i] = le.get(offset + i);
                    }
                    UmlShmRingFormat.acquireFence();
                }
            };
        }
    }

    public record DirtyRect(int x, int y, int width, int height) {}

    public record DamageHistoryEntry(
            long frameSeq, int width, int height, DirtyRect dirtyRect) {}

    public record GlobalHeader(
            int magic,
            int version,
            int slotCount,
            int slotStrideBytes,
            int slotsBaseOffset,
            int maxDamageHistory,
            long latestFrameSeq,
            int latestSlotIndex,
            int activeWidth,
            int activeHeight,
            int activeStride,
            int activeFormat,
            int flags,
            String generation,
            long latestPublishNs) {}

    public record SlotHeader(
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
            DirtyRect unionDirty,
            List<DirtyRect> rects) {
        public SlotHeader {
            Objects.requireNonNull(unionDirty, "unionDirty");
            rects = List.copyOf(Objects.requireNonNull(rects, "rects"));
        }

        public boolean isFullFrame() {
            return (flags & SLOT_FLAG_FULL_FRAME) != 0;
        }

        public boolean isCommitted() {
            return writeSeq > 0L && (writeSeq & 1L) == 0L;
        }
    }

    public record ValidatedFrame(
            GlobalHeader globalHeader,
            SlotHeader slotHeader,
            DirtyRect mergedDirtyRect,
            long payloadOffset,
            int payloadBytes) {}

    public static int slotHeaderOffset(int slotIndex) {
        if (slotIndex < 0 || slotIndex >= MAX_SLOT_COUNT) {
            throw new IllegalArgumentException("slotIndex out of range: " + slotIndex);
        }
        return SLOT_HEADER_BASE_OFFSET + slotIndex * SLOT_HEADER_SIZE_BYTES;
    }

    public static int damageHistoryEntryOffset(long frameSeq) {
        int index = (int) (frameSeq & (MAX_DAMAGE_HISTORY - 1L));
        return DAMAGE_HISTORY_BASE_OFFSET + index * DAMAGE_HISTORY_ENTRY_SIZE_BYTES;
    }

    public static long slotPayloadOffset(GlobalHeader global, int slotIndex) {
        Objects.requireNonNull(global, "global");
        if (slotIndex < 0 || slotIndex >= global.slotCount()) {
            throw new IllegalArgumentException("slotIndex out of range: " + slotIndex);
        }
        return (long) global.slotsBaseOffset() + (long) slotIndex * global.slotStrideBytes();
    }

    public static boolean isValidGeneration(String generation) {
        if (generation == null || generation.length() != GENERATION_LENGTH) {
            return false;
        }
        for (int i = 0; i < GENERATION_LENGTH; i++) {
            char c = generation.charAt(i);
            boolean digit = c >= '0' && c <= '9';
            boolean lowerHex = c >= 'a' && c <= 'f';
            if (!digit && !lowerHex) {
                return false;
            }
        }
        return true;
    }

    /**
     * Parses and validates the global SHM header fail-closed. If {@code expectedGeneration} is
     * non-null, it must be valid and match the header's generation byte-for-byte.
     */
    public static GlobalHeader parseAndValidateGlobalHeader(
            ShmMemoryView view, String expectedGeneration) {
        Objects.requireNonNull(view, "view");
        if (expectedGeneration != null && !isValidGeneration(expectedGeneration)) {
            throw new IllegalArgumentException("invalid expectedGeneration");
        }
        if (view.capacity() < SLOTS_BASE_OFFSET) {
            throw new IllegalArgumentException(
                    "SHM mapping capacity too small: " + view.capacity());
        }

        int magic = view.loadAcquireInt(OFF_GLOBAL_MAGIC);
        if (magic != MAGIC) {
            throw new IllegalArgumentException("invalid USHM magic: 0x" + Integer.toHexString(magic));
        }
        int version = view.loadAcquireInt(OFF_GLOBAL_VERSION);
        if (version != VERSION) {
            throw new IllegalArgumentException("unsupported USHM version: " + version);
        }
        int slotCount = view.loadAcquireInt(OFF_GLOBAL_SLOT_COUNT);
        if (slotCount < MIN_SLOT_COUNT || slotCount > MAX_SLOT_COUNT) {
            throw new IllegalArgumentException("invalid slotCount: " + slotCount);
        }
        int slotStrideBytes = view.loadAcquireInt(OFF_GLOBAL_SLOT_STRIDE_BYTES);
        if (slotStrideBytes <= 0 || (slotStrideBytes & 4095) != 0) {
            throw new IllegalArgumentException("invalid slotStrideBytes: " + slotStrideBytes);
        }
        int slotsBaseOffset = view.loadAcquireInt(OFF_GLOBAL_SLOTS_BASE_OFFSET);
        if (slotsBaseOffset < SLOTS_BASE_OFFSET || (slotsBaseOffset & 4095) != 0) {
            throw new IllegalArgumentException("invalid slotsBaseOffset: " + slotsBaseOffset);
        }
        long requiredCapacity = (long) slotsBaseOffset + (long) slotCount * slotStrideBytes;
        if (requiredCapacity <= 0L || requiredCapacity > view.capacity()) {
            throw new IllegalArgumentException(
                    "SHM mapping capacity " + view.capacity() + " < required " + requiredCapacity);
        }
        int maxDamageHistory = view.loadAcquireInt(OFF_GLOBAL_MAX_DAMAGE_HISTORY);
        if (maxDamageHistory != MAX_DAMAGE_HISTORY) {
            throw new IllegalArgumentException("invalid maxDamageHistory: " + maxDamageHistory);
        }

        long latestFrameSeq = view.loadAcquireLong(OFF_GLOBAL_LATEST_FRAME_SEQ);
        if (latestFrameSeq < 0L) {
            throw new IllegalArgumentException("negative latestFrameSeq: " + latestFrameSeq);
        }
        int latestSlotIndex = view.loadAcquireInt(OFF_GLOBAL_LATEST_SLOT_INDEX);
        if (latestSlotIndex < 0 || latestSlotIndex >= slotCount) {
            throw new IllegalArgumentException("invalid latestSlotIndex: " + latestSlotIndex);
        }
        int activeWidth = view.loadAcquireInt(OFF_GLOBAL_ACTIVE_WIDTH);
        int activeHeight = view.loadAcquireInt(OFF_GLOBAL_ACTIVE_HEIGHT);
        int activeStride = view.loadAcquireInt(OFF_GLOBAL_ACTIVE_STRIDE);
        int activeFormat = view.loadAcquireInt(OFF_GLOBAL_ACTIVE_FORMAT);
        int flags = view.loadAcquireInt(OFF_GLOBAL_FLAGS);

        if (activeWidth < 0 || activeHeight < 0 || activeStride < 0) {
            throw new IllegalArgumentException("negative active dimensions in global header");
        }
        if (latestFrameSeq > 0L) {
            validateFrameGeometry(activeWidth, activeHeight, activeStride, activeFormat, slotStrideBytes);
        } else if (activeFormat != 0 && activeFormat != FORMAT_RGBA_8888) {
            throw new IllegalArgumentException("unsupported activeFormat: " + activeFormat);
        }

        byte[] genBytes = new byte[GENERATION_LENGTH];
        view.copyBytes(OFF_GLOBAL_GENERATION, genBytes, 0, GENERATION_LENGTH);
        String generation = new String(genBytes, StandardCharsets.US_ASCII);
        if (!isValidGeneration(generation)) {
            throw new IllegalArgumentException("invalid generation field in SHM global header");
        }
        if (expectedGeneration != null && !expectedGeneration.equals(generation)) {
            throw new IllegalArgumentException("SHM generation mismatch");
        }

        long latestPublishNs = view.loadAcquireLong(OFF_GLOBAL_LATEST_PUBLISH_NS);
        return new GlobalHeader(
                magic,
                version,
                slotCount,
                slotStrideBytes,
                slotsBaseOffset,
                maxDamageHistory,
                latestFrameSeq,
                latestSlotIndex,
                activeWidth,
                activeHeight,
                activeStride,
                activeFormat,
                flags,
                generation,
                latestPublishNs);
    }

    /** Parses and validates one committed slot header fail-closed. */
    public static SlotHeader parseAndValidateSlotHeader(
            ShmMemoryView view, GlobalHeader global, int slotIndex) {
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(global, "global");
        if (slotIndex < 0 || slotIndex >= global.slotCount()) {
            throw new IllegalArgumentException("slotIndex out of range: " + slotIndex);
        }

        int base = slotHeaderOffset(slotIndex);
        long writeSeq = view.loadAcquireLong(base + OFF_SLOT_WRITE_SEQ);
        if (writeSeq <= 0L || (writeSeq & 1L) != 0L) {
            throw new IllegalArgumentException("slot is uncommitted or write in progress: " + writeSeq);
        }
        long frameSeq = view.loadAcquireLong(base + OFF_SLOT_FRAME_SEQ);
        if (frameSeq <= 0L) {
            throw new IllegalArgumentException("invalid slot frameSeq: " + frameSeq);
        }
        long publishNs = view.loadAcquireLong(base + OFF_SLOT_PUBLISH_NS);
        int width = view.loadAcquireInt(base + OFF_SLOT_WIDTH);
        int height = view.loadAcquireInt(base + OFF_SLOT_HEIGHT);
        int stride = view.loadAcquireInt(base + OFF_SLOT_STRIDE);
        int format = view.loadAcquireInt(base + OFF_SLOT_FORMAT);
        int damageCount = view.loadAcquireInt(base + OFF_SLOT_DAMAGE_COUNT);
        int flags = view.loadAcquireInt(base + OFF_SLOT_FLAGS);

        int frameBytes = validateFrameGeometry(width, height, stride, format, global.slotStrideBytes());
        long payloadOffset = slotPayloadOffset(global, slotIndex);
        if (payloadOffset < global.slotsBaseOffset()
                || payloadOffset + frameBytes > view.capacity()
                || payloadOffset + frameBytes > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("slot payload exceeds SHM mapping capacity");
        }

        if (damageCount < 0 || damageCount > MAX_SLOT_RECTS) {
            throw new IllegalArgumentException("invalid damageCount: " + damageCount);
        }

        int ux = view.loadAcquireInt(base + OFF_SLOT_UNION_DIRTY_X);
        int uy = view.loadAcquireInt(base + OFF_SLOT_UNION_DIRTY_Y);
        int uw = view.loadAcquireInt(base + OFF_SLOT_UNION_DIRTY_W);
        int uh = view.loadAcquireInt(base + OFF_SLOT_UNION_DIRTY_H);
        DirtyRect unionDirty = validateDirtyRect(ux, uy, uw, uh, width, height);

        List<DirtyRect> rects = new ArrayList<>(damageCount);
        for (int i = 0; i < damageCount; i++) {
            int rectBase = base + OFF_SLOT_RECTS + i * 16;
            int rx = view.loadAcquireInt(rectBase);
            int ry = view.loadAcquireInt(rectBase + 4);
            int rw = view.loadAcquireInt(rectBase + 8);
            int rh = view.loadAcquireInt(rectBase + 12);
            rects.add(validateDirtyRect(rx, ry, rw, rh, width, height));
        }

        return new SlotHeader(
                slotIndex,
                writeSeq,
                frameSeq,
                publishNs,
                width,
                height,
                stride,
                format,
                damageCount,
                flags,
                unionDirty,
                rects);
    }

    /**
     * Merges damage history entries for {@code (lastPresentedSeq + 1 .. latestSlot.frameSeq)} if
     * the gap is within {@code 1..16} and all intermediate dimensions and rectangles match; otherwise
     * falls back to the full frame {@code (0, 0, width, height)}.
     */
    public static DirtyRect mergeDirtyRects(
            ByteBuffer meta, long lastPresentedSeq, SlotHeader latestSlot) {
        Objects.requireNonNull(meta, "meta");
        return mergeDirtyRects(ShmMemoryView.fromByteBuffer(meta), lastPresentedSeq, latestSlot);
    }

    public static DirtyRect mergeDirtyRects(
            ShmMemoryView view, long lastPresentedSeq, SlotHeader latestSlot) {
        Objects.requireNonNull(view, "view");
        Objects.requireNonNull(latestSlot, "latestSlot");

        DirtyRect fullFrame = new DirtyRect(0, 0, latestSlot.width(), latestSlot.height());
        if (latestSlot.isFullFrame() || lastPresentedSeq <= 0L) {
            return fullFrame;
        }
        long gap = latestSlot.frameSeq() - lastPresentedSeq;
        if (gap <= 0L || gap > MAX_DAMAGE_HISTORY) {
            return fullFrame;
        }
        if (gap == 1L) {
            return latestSlot.unionDirty();
        }
        if (view.capacity() < DAMAGE_HISTORY_END_OFFSET) {
            return fullFrame;
        }

        DirtyRect latestUnion = latestSlot.unionDirty();
        int minX = latestUnion.x();
        int minY = latestUnion.y();
        int maxX = latestUnion.x() + latestUnion.width();
        int maxY = latestUnion.y() + latestUnion.height();

        for (long seq = lastPresentedSeq + 1L; seq < latestSlot.frameSeq(); seq++) {
            DamageHistoryEntry entry = readDamageHistoryEntry(view, seq);
            if (entry.frameSeq() != seq
                    || entry.width() != latestSlot.width()
                    || entry.height() != latestSlot.height()) {
                return fullFrame;
            }
            DirtyRect d = entry.dirtyRect();
            if (!isDirtyRectWithinBounds(d.x(), d.y(), d.width(), d.height(),
                    latestSlot.width(), latestSlot.height())) {
                return fullFrame;
            }
            minX = Math.min(minX, d.x());
            minY = Math.min(minY, d.y());
            maxX = Math.max(maxX, d.x() + d.width());
            maxY = Math.max(maxY, d.y() + d.height());
        }
        return new DirtyRect(minX, minY, maxX - minX, maxY - minY);
    }

    /** Convenience end-to-end validator for one committed slot. */
    public static ValidatedFrame validateFrame(
            ShmMemoryView view,
            String expectedGeneration,
            int slotIndex,
            long lastPresentedSeq) {
        GlobalHeader global = parseAndValidateGlobalHeader(view, expectedGeneration);
        SlotHeader slot = parseAndValidateSlotHeader(view, global, slotIndex);
        DirtyRect merged = mergeDirtyRects(view, lastPresentedSeq, slot);
        long payloadOffset = slotPayloadOffset(global, slotIndex);
        int payloadBytes = slot.stride() * slot.height();
        return new ValidatedFrame(global, slot, merged, payloadOffset, payloadBytes);
    }

    private static DamageHistoryEntry readDamageHistoryEntry(ShmMemoryView view, long frameSeq) {
        int base = damageHistoryEntryOffset(frameSeq);
        long seq = view.loadAcquireLong(base + OFF_HIST_FRAME_SEQ);
        int width = view.loadAcquireInt(base + OFF_HIST_WIDTH);
        int height = view.loadAcquireInt(base + OFF_HIST_HEIGHT);
        int dx = view.loadAcquireInt(base + OFF_HIST_DIRTY_X);
        int dy = view.loadAcquireInt(base + OFF_HIST_DIRTY_Y);
        int dw = view.loadAcquireInt(base + OFF_HIST_DIRTY_W);
        int dh = view.loadAcquireInt(base + OFF_HIST_DIRTY_H);
        return new DamageHistoryEntry(seq, width, height, new DirtyRect(dx, dy, dw, dh));
    }

    private static int validateFrameGeometry(
            int width, int height, int stride, int format, int slotStrideBytes) {
        if (width <= 0
                || width > DisplayViewportBudget.MAX_EDGE
                || height <= 0
                || height > DisplayViewportBudget.MAX_EDGE
                || (long) width * height > DisplayViewportBudget.MAX_PIXELS) {
            throw new IllegalArgumentException(
                    "frame dimensions exceed viewport budget: " + width + "x" + height);
        }
        if (format != FORMAT_RGBA_8888) {
            throw new IllegalArgumentException("unsupported SHM pixel format: " + format);
        }
        if (stride < (long) width * 4L || (stride & 3) != 0) {
            throw new IllegalArgumentException("invalid frame stride: " + stride);
        }
        long frameBytes = (long) stride * height;
        if (frameBytes <= 0L
                || frameBytes > DisplayViewportBudget.MAX_BYTES
                || frameBytes > slotStrideBytes) {
            throw new IllegalArgumentException(
                    "frame byte size exceeds budget or slot stride: " + frameBytes);
        }
        return (int) frameBytes;
    }

    private static DirtyRect validateDirtyRect(
            int x, int y, int w, int h, int frameWidth, int frameHeight) {
        if (!isDirtyRectWithinBounds(x, y, w, h, frameWidth, frameHeight)) {
            throw new IllegalArgumentException(
                    "dirty rect out of bounds: (" + x + "," + y + "," + w + "," + h
                            + ") for " + frameWidth + "x" + frameHeight);
        }
        return new DirtyRect(x, y, w, h);
    }

    private static boolean isDirtyRectWithinBounds(
            int x, int y, int w, int h, int frameWidth, int frameHeight) {
        return x >= 0
                && y >= 0
                && w > 0
                && h > 0
                && (long) x + w <= frameWidth
                && (long) y + h <= frameHeight;
    }
}
