package io.github.nyzeep.orchestella.runtime.contract;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public final class DisplayFrameDataDirectBufferTest {

    @Test
    public void wrapsDirectBufferZeroCopyAsReadOnlySliceAndPreservesCallerPosition() {
        ByteBuffer backing = ByteBuffer.allocateDirect(64);
        backing.position(8);
        byte[] pixels = {
            (byte) 0x11, (byte) 0x22, (byte) 0x33, (byte) 0xFF,
            (byte) 0x44, (byte) 0x55, (byte) 0x66, (byte) 0x80,
            (byte) 0x77, (byte) 0x88, (byte) 0x99, (byte) 0x40,
            (byte) 0xAA, (byte) 0xBB, (byte) 0xCC, (byte) 0xFF,
        };
        backing.put(pixels);
        backing.position(8);
        backing.limit(40);

        AtomicInteger pin = new AtomicInteger(0);
        DisplayChannel.FrameData frame = DisplayChannel.FrameData.fromDirectReadOnly(
                2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                backing, 42L, 123456L, 1, 0, 1, 2, pin);

        // Caller buffer position/limit must remain untouched.
        assertEquals(8, backing.position());
        assertEquals(40, backing.limit());

        // asReadOnlyBuffer returns a direct, read-only, exact-sized view (zero-copy).
        ByteBuffer view = frame.asReadOnlyBuffer();
        assertTrue(view.isDirect());
        assertTrue(view.isReadOnly());
        assertEquals(0, view.position());
        assertEquals(16, view.remaining());
        assertThrows(ReadOnlyBufferException.class, () -> view.put((byte) 0));

        byte[] readFromView = new byte[16];
        view.get(readFromView);
        assertArrayEquals(pixels, readFromView);

        // Repeated calls return independent position=0 duplicates.
        assertEquals(0, frame.asReadOnlyBuffer().position());
        assertEquals(16, frame.asReadOnlyBuffer().remaining());

        // data() copies out a fresh byte[] compatible with DesktopPresentationGate.
        byte[] copied = frame.data();
        assertArrayEquals(pixels, copied);
        copied[0] = 0;
        assertEquals((byte) 0x11, frame.asReadOnlyBuffer().get(0));

        // Read pin acquire/release works identically.
        frame.acquireRead();
        assertEquals(1, pin.get());
        frame.releaseRead();
        assertEquals(0, pin.get());

        assertEquals(1, frame.dirtyX());
        assertEquals(0, frame.dirtyY());
        assertEquals(1, frame.dirtyWidth());
        assertEquals(2, frame.dirtyHeight());
        assertFalse(frame.isFullFrameDirty());
    }

    @Test
    public void unpacksArgbAndMatchesHeapFrameEqualityHashCodeAndToString() {
        byte[] pixels = {
            (byte) 0x10, (byte) 0x20, (byte) 0x30, (byte) 0xFF,
            (byte) 0x40, (byte) 0x50, (byte) 0x60, (byte) 0xAA,
            0x00, 0x00, 0x00, 0x00, // 4-byte row padding (stride=12 for width=2)
            (byte) 0x70, (byte) 0x80, (byte) 0x90, (byte) 0x55,
            (byte) 0xA0, (byte) 0xB0, (byte) 0xC0, (byte) 0xFF,
            0x00, 0x00, 0x00, 0x00,
        };
        ByteBuffer direct = ByteBuffer.allocateDirect(pixels.length);
        direct.put(pixels).flip();

        DisplayChannel.FrameData directFrame = DisplayChannel.FrameData.fromDirectReadOnly(
                2, 2, 12, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                direct, 7L, 999L, 0, 0, 2, 2);
        DisplayChannel.FrameData heapFrame = DisplayChannel.FrameData.fromOwned(
                2, 2, 12, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                pixels.clone(), 7L, 999L, 0, 0, 2, 2);

        int[] directArgb = new int[4];
        int[] heapArgb = new int[4];
        directFrame.unpackArgbInto(directArgb);
        heapFrame.unpackArgbInto(heapArgb);
        assertArrayEquals(
                new int[] {0xFF102030, 0xAA405060, 0x55708090, 0xFFA0B0C0},
                directArgb);
        assertArrayEquals(heapArgb, directArgb);

        assertEquals(heapFrame, directFrame);
        assertEquals(directFrame, heapFrame);
        assertEquals(heapFrame.hashCode(), directFrame.hashCode());
        assertEquals(heapFrame.toString(), directFrame.toString());

        byte[] differentPixels = pixels.clone();
        differentPixels[0] = 0x11;
        DisplayChannel.FrameData differentHeap = DisplayChannel.FrameData.fromOwned(
                2, 2, 12, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                differentPixels, 7L, 999L, 0, 0, 2, 2);
        assertNotEquals(differentHeap, directFrame);
    }

    @Test
    public void unpacksAllSupportedPixelFormatsFromDirectBuffer() {
        byte[] rgba = {(byte) 0x12, (byte) 0x34, (byte) 0x56, (byte) 0x78};
        ByteBuffer direct = ByteBuffer.allocateDirect(4);
        direct.put(rgba).flip();

        int[] out = new int[1];

        DisplayChannel.FrameData.fromDirectReadOnly(
                        1, 1, 4, DisplayChannel.FrameData.FORMAT_RGBA_8888, direct, 1, 1, 0, 0, 1, 1)
                .unpackArgbInto(out);
        assertEquals(0x78123456, out[0]);

        DisplayChannel.FrameData.fromDirectReadOnly(
                        1, 1, 4, DisplayChannel.FrameData.FORMAT_RGBX_8888, direct, 1, 1, 0, 0, 1, 1)
                .unpackArgbInto(out);
        assertEquals(0xFF123456, out[0]);

        DisplayChannel.FrameData.fromDirectReadOnly(
                        1, 1, 4, DisplayChannel.FrameData.FORMAT_BGRA_8888, direct, 1, 1, 0, 0, 1, 1)
                .unpackArgbInto(out);
        assertEquals(0x78563412, out[0]);

        DisplayChannel.FrameData.fromDirectReadOnly(
                        1, 1, 4, DisplayChannel.FrameData.FORMAT_BGRX_8888, direct, 1, 1, 0, 0, 1, 1)
                .unpackArgbInto(out);
        assertEquals(0xFF563412, out[0]);
    }

    @Test
    public void rejectsNullNonDirectShortAndInvalidMetadataFailClosed() {
        ByteBuffer heap = ByteBuffer.allocate(16);
        ByteBuffer directShort = ByteBuffer.allocateDirect(15);
        ByteBuffer directOk = ByteBuffer.allocateDirect(16);

        assertThrows(
                NullPointerException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        null, 1, 1, 0, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        heap, 1, 1, 0, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        directShort, 1, 1, 0, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        directOk, 1, 1, 1, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        0, 2, 8, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        directOk, 1, 1, 0, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 6, DisplayChannel.FrameData.FORMAT_RGBA_8888,
                        directOk, 1, 1, 0, 0, 2, 2));

        assertThrows(
                IllegalArgumentException.class,
                () -> DisplayChannel.FrameData.fromDirectReadOnly(
                        2, 2, 8, 99,
                        directOk, 1, 1, 0, 0, 2, 2));
    }
}
