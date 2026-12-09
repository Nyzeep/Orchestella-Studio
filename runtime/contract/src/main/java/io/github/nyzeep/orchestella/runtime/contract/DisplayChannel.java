package io.github.nyzeep.orchestella.runtime.contract;

import io.github.nyzeep.orchestella.runtime.contract.display.DisplayViewportBudget;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Transport-neutral abstraction for the guest graphics output channel presented on the host
 * (decoded frames plus guest-bound input control). The interface name does not imply a wire
 * protocol: the current production data plane is RFB 3.8 CPU-copy (see ADR-0017).
 *
 * <p>Conforms to ADR-0002 and ADR-0017: decouples UX display rendering from whether the underlying
 * data channel is transported over UNIX LocalSockets (QEMU software mode) or vsock port 9103 (AVF hardware mode).
 */
public interface DisplayChannel extends AutoCloseable {
    /** Connection lifecycle states. */
    enum ConnectionState {
        CONNECTED,
        DISCONNECTED,
        ERROR
    }

    /**
     * Returns the current lifecycle state of this channel.
     *
     * @return current connection state
     */
    ConnectionState state();

    /**
     * Checks if the channel is currently in the {@link ConnectionState#CONNECTED} state.
     *
     * @return true if connected
     */
    default boolean isConnected() {
        return state() == ConnectionState.CONNECTED;
    }

    /**
     * Adds an observer for connection state transitions.
     *
     * @param listener state transition listener
     */
    void addStateListener(StateListener listener);

    /**
     * Removes a previously registered state listener.
     *
     * @param listener state transition listener
     */
    void removeStateListener(StateListener listener);

    /**
     * Registers a callback for receiving decoded video/compositor frame buffers.
     *
     * @param listener frame listener
     */
    void registerFrameListener(FrameListener listener);

    /**
     * Unregisters a frame callback.
     *
     * @param listener frame listener
     */
    void unregisterFrameListener(FrameListener listener);

    /**
     * Submits a strategy-neutral input event over the channel down to the guest Wayland compositor.
     *
     * @param event input event (pointer, touch, key, text commit)
     * @return true if accepted and queued/sent, false if disconnected or rejected
     */
    boolean sendInputEvent(InputEvent event);

    /**
     * Registers a callback for receiving remote clipboard updates (e.g. RFB ServerCutText /
     * ExtendedClipboard UTF-8 text). Implementations without clipboard support may ignore.
     */
    default void registerClipboardListener(ClipboardListener listener) {}

    /** Unregisters a previously registered clipboard callback. */
    default void unregisterClipboardListener(ClipboardListener listener) {}

    /**
     * Sends clipboard text to the guest display server (e.g. RFB ClientCutText /
     * ExtendedClipboard UTF-8). Payloads exceeding {@link BridgeControl#MAX_CLIPBOARD_PAYLOAD_BYTES}
     * MUST be rejected without logging plaintext.
     *
     * @return true if accepted and queued/sent, false if disconnected, unsupported, or rejected
     */
    default boolean sendClipboardText(String text) {
        return false;
    }

    /**
     * Closes this channel and releases associated buffers and transport handles.
     */
    @Override
    void close();

    /** Observer for channel state transitions and error events. */
    @FunctionalInterface
    interface StateListener {
        void onStateChanged(ConnectionState newState, String message);
    }

    /** Callback for new frame buffers ready to be presented on the host SurfaceView. */
    @FunctionalInterface
    interface FrameListener {
        void onFrameAvailable(FrameData frame);
    }

    /** Callback for remote clipboard text delivered over the display channel. */
    @FunctionalInterface
    interface ClipboardListener {
        void onClipboardText(String text);
    }

    /**
     * Immutable container for pixel frame buffer data exchanged between guest compositor and host renderer.
     */
    final class FrameData {
        public static final int FORMAT_RGBA_8888 = 1;
        public static final int FORMAT_RGBX_8888 = 2;
        public static final int FORMAT_BGRA_8888 = 3;
        public static final int FORMAT_BGRX_8888 = 4;

        private final int width;
        private final int height;
        private final int stride;
        private final int format;
        private final byte[] data;
        private final ByteBuffer directBuffer;
        private final long frameId;
        private final long timestampNs;
        private final String captureGeneration;
        private final int dirtyX;
        private final int dirtyY;
        private final int dirtyWidth;
        private final int dirtyHeight;
        private final AtomicInteger readPin;
        private final ReadAccess mappedReadAccess;
        private final long seqlockBaseAddress;
        private final int seqlockSeqOffset;
        private final long seqlockExpectedSeq;

        public FrameData(
                int width,
                int height,
                int stride,
                int format,
                byte[] data,
                long frameId,
                long timestampNs) {
            this(width, height, stride, format, data, frameId, timestampNs,
                    0, 0, width, height, true, null);
        }

        private static int validateFrameMetadata(
                int width,
                int height,
                int stride,
                int format,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight) {
            if (width <= 0 || width > DisplayViewportBudget.MAX_EDGE
                    || height <= 0 || height > DisplayViewportBudget.MAX_EDGE
                    || (long) width * height > DisplayViewportBudget.MAX_PIXELS) {
                throw new IllegalArgumentException("frame dimensions exceed the display budget");
            }
            if (stride < (long) width * 4 || (stride & 3) != 0
                    || (long) stride * height > DisplayViewportBudget.MAX_BYTES) {
                throw new IllegalArgumentException("invalid frame stride or byte budget");
            }
            if (format < FORMAT_RGBA_8888 || format > FORMAT_BGRX_8888) {
                throw new IllegalArgumentException("unsupported frame format");
            }
            if (dirtyX < 0 || dirtyY < 0 || dirtyWidth <= 0 || dirtyHeight <= 0
                    || (long) dirtyX + dirtyWidth > width
                    || (long) dirtyY + dirtyHeight > height) {
                throw new IllegalArgumentException("dirty rectangle out of frame bounds");
            }
            return stride * height;
        }

        private FrameData(
                int width,
                int height,
                int stride,
                int format,
                byte[] data,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                boolean cloneData,
                AtomicInteger readPin) {
            int requiredBytes = validateFrameMetadata(
                    width, height, stride, format, dirtyX, dirtyY, dirtyWidth, dirtyHeight);
            Objects.requireNonNull(data, "data");
            if (data.length != requiredBytes) {
                throw new IllegalArgumentException("frame payload does not match stride and height");
            }
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.format = format;
            this.data = cloneData ? data.clone() : data;
            this.directBuffer = null;
            this.frameId = frameId;
            this.timestampNs = timestampNs;
            this.captureGeneration = null;
            this.dirtyX = dirtyX;
            this.dirtyY = dirtyY;
            this.dirtyWidth = dirtyWidth;
            this.dirtyHeight = dirtyHeight;
            this.readPin = readPin;
            this.mappedReadAccess = null;
            this.seqlockBaseAddress = 0L;
            this.seqlockSeqOffset = 0;
            this.seqlockExpectedSeq = 0L;
        }

        private FrameData(
                int width,
                int height,
                int stride,
                int format,
                ByteBuffer directReadOnly,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                AtomicInteger readPin,
                ReadAccess mappedReadAccess,
                long seqlockBaseAddress,
                int seqlockSeqOffset,
                long seqlockExpectedSeq) {
            int requiredBytes = validateFrameMetadata(
                    width, height, stride, format, dirtyX, dirtyY, dirtyWidth, dirtyHeight);
            Objects.requireNonNull(directReadOnly, "directReadOnly");
            if (!directReadOnly.isDirect()) {
                throw new IllegalArgumentException("directReadOnly must be a direct ByteBuffer");
            }
            if (directReadOnly.remaining() < requiredBytes) {
                throw new IllegalArgumentException("direct frame payload shorter than stride * height");
            }
            ByteBuffer sliced = directReadOnly.slice();
            sliced.limit(requiredBytes);
            this.width = width;
            this.height = height;
            this.stride = stride;
            this.format = format;
            this.data = null;
            this.directBuffer = sliced.asReadOnlyBuffer();
            this.frameId = frameId;
            this.timestampNs = timestampNs;
            this.captureGeneration = null;
            this.dirtyX = dirtyX;
            this.dirtyY = dirtyY;
            this.dirtyWidth = dirtyWidth;
            this.dirtyHeight = dirtyHeight;
            this.readPin = readPin;
            this.mappedReadAccess = mappedReadAccess;
            this.seqlockBaseAddress = seqlockBaseAddress;
            this.seqlockSeqOffset = seqlockSeqOffset;
            this.seqlockExpectedSeq = seqlockExpectedSeq;
        }

        private FrameData(FrameData frame, String captureGeneration) {
            this.width = frame.width;
            this.height = frame.height;
            this.stride = frame.stride;
            this.format = frame.format;
            this.data = frame.data;
            this.directBuffer = frame.directBuffer;
            this.frameId = frame.frameId;
            this.timestampNs = frame.timestampNs;
            this.captureGeneration = captureGeneration;
            this.dirtyX = frame.dirtyX;
            this.dirtyY = frame.dirtyY;
            this.dirtyWidth = frame.dirtyWidth;
            this.dirtyHeight = frame.dirtyHeight;
            this.readPin = frame.readPin;
            this.mappedReadAccess = frame.mappedReadAccess;
            this.seqlockBaseAddress = frame.seqlockBaseAddress;
            this.seqlockSeqOffset = frame.seqlockSeqOffset;
            this.seqlockExpectedSeq = frame.seqlockExpectedSeq;
        }

        /** Binds the producer's verified capture generation while retaining the pixel backing. */
        public FrameData withCaptureGeneration(String generation) {
            Objects.requireNonNull(generation, "generation");
            if (captureGeneration == null) {
                return new FrameData(this, generation);
            }
            if (!captureGeneration.equals(generation)) {
                throw new IllegalStateException("a captured frame cannot change generation");
            }
            return this;
        }

        /** Capture generation supplied by the transport, or null for an untagged frame. */
        public String captureGeneration() {
            return captureGeneration;
        }

        /**
         * Wraps an exclusively owned pixel buffer without defensive copying.
         *
         * <p>Callers MUST NOT mutate {@code ownedData} while readers hold this frame.
         */
        public static FrameData fromOwned(
                int width,
                int height,
                int stride,
                int format,
                byte[] ownedData,
                long frameId,
                long timestampNs) {
            return new FrameData(
                    width, height, stride, format, ownedData, frameId, timestampNs,
                    0, 0, width, height, false, null);
        }

        /**
         * Wraps an owned pixel buffer with explicit dirty-rectangle metadata and optional slot
         * reader-pin counter for lock-free multi-slot reuse without full-frame cloning.
         */
        public static FrameData fromOwned(
                int width,
                int height,
                int stride,
                int format,
                byte[] ownedData,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                AtomicInteger readPin) {
            return new FrameData(
                    width, height, stride, format, ownedData, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, false, readPin);
        }

        public static FrameData fromOwned(
                int width,
                int height,
                int stride,
                int format,
                byte[] ownedData,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight) {
            return fromOwned(
                    width, height, stride, format, ownedData, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, null);
        }

        /**
         * Wraps a direct read-only pixel {@link ByteBuffer} (e.g. a {@code MAP_SHARED} read-only
         * SHM slot slice) without copying pixel bytes.
         */
        public static FrameData fromDirectReadOnly(
                int width,
                int height,
                int stride,
                int format,
                ByteBuffer directReadOnly,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                AtomicInteger readPin) {
            return fromDirectReadOnly(
                    width, height, stride, format, directReadOnly, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, readPin, 0L, 0, 0L);
        }

        public static FrameData fromDirectReadOnly(
                int width,
                int height,
                int stride,
                int format,
                ByteBuffer directReadOnly,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                AtomicInteger readPin,
                long seqlockBaseAddress,
                int seqlockSeqOffset,
                long seqlockExpectedSeq) {
            return new FrameData(
                    width, height, stride, format, directReadOnly, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, readPin, null,
                    seqlockBaseAddress, seqlockSeqOffset, seqlockExpectedSeq);
        }

        /** Owns the read lifetime of an externally mapped pixel buffer. */
        public interface ReadAccess {
            boolean tryAcquire();
            void release();
        }

        public static FrameData fromMappedReadOnly(
                int width,
                int height,
                int stride,
                int format,
                ByteBuffer directReadOnly,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight,
                ReadAccess readAccess,
                long seqlockBaseAddress,
                int seqlockSeqOffset,
                long seqlockExpectedSeq) {
            return new FrameData(
                    width, height, stride, format, directReadOnly, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, null,
                    Objects.requireNonNull(readAccess, "readAccess"),
                    seqlockBaseAddress, seqlockSeqOffset, seqlockExpectedSeq);
        }

        public static FrameData fromDirectReadOnly(
                int width,
                int height,
                int stride,
                int format,
                ByteBuffer directReadOnly,
                long frameId,
                long timestampNs,
                int dirtyX,
                int dirtyY,
                int dirtyWidth,
                int dirtyHeight) {
            return fromDirectReadOnly(
                    width, height, stride, format, directReadOnly, frameId, timestampNs,
                    dirtyX, dirtyY, dirtyWidth, dirtyHeight, null);
        }

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }

        public int stride() {
            return stride;
        }

        public int format() {
            return format;
        }

        public int dirtyX() {
            return dirtyX;
        }

        public int dirtyY() {
            return dirtyY;
        }

        public int dirtyWidth() {
            return dirtyWidth;
        }

        public int dirtyHeight() {
            return dirtyHeight;
        }

        public boolean isFullFrameDirty() {
            return dirtyX == 0 && dirtyY == 0 && dirtyWidth == width && dirtyHeight == height;
        }

        public boolean hasSeqlock() {
            return seqlockBaseAddress != 0L
                    && seqlockSeqOffset >= 0
                    && (seqlockSeqOffset & 7) == 0
                    && seqlockExpectedSeq > 0L
                    && (seqlockExpectedSeq & 1L) == 0L;
        }

        public long seqlockBaseAddress() {
            return seqlockBaseAddress;
        }

        public int seqlockSeqOffset() {
            return seqlockSeqOffset;
        }

        public long seqlockExpectedSeq() {
            return seqlockExpectedSeq;
        }

        /**
         * Pins the backing buffer slot while a consumer thread reads from {@link #asReadOnlyBuffer()}
         * or {@link #unpackArgbInto(int[])}. On success, pair with {@link #releaseRead()}.
         * A retired backing mapping rejects new reads.
         */
        public boolean acquireRead() {
            if (mappedReadAccess != null) {
                return mappedReadAccess.tryAcquire();
            }
            if (readPin != null) {
                readPin.incrementAndGet();
            }
            return true;
        }

        /** Releases a read pin previously acquired via {@link #acquireRead()}. */
        public void releaseRead() {
            if (mappedReadAccess != null) {
                mappedReadAccess.release();
            } else if (readPin != null) {
                readPin.decrementAndGet();
            }
        }

        public byte[] data() {
            if (directBuffer != null) {
                byte[] copy = new byte[directBuffer.remaining()];
                directBuffer.duplicate().get(copy);
                return copy;
            }
            return data.clone();
        }

        /**
         * Returns an uncloned read-only {@link ByteBuffer} view over the internal pixel storage
         * (direct when created via {@link #fromDirectReadOnly}, heap otherwise).
         */
        public ByteBuffer asReadOnlyBuffer() {
            if (directBuffer != null) {
                return directBuffer.duplicate();
            }
            return ByteBuffer.wrap(data).asReadOnlyBuffer();
        }

        /**
         * Unpacks pixels into 32-bit ARGB integers ({@code 0xAARRGGBB}) without cloning {@code data}.
         */
        public void unpackArgbInto(int[] outPixels) {
            Objects.requireNonNull(outPixels, "outPixels");
            int requiredPixels = width * height;
            if (outPixels.length < requiredPixels) {
                throw new IllegalArgumentException(
                        "outPixels length " + outPixels.length + " < " + requiredPixels);
            }
            for (int y = 0; y < height; y++) {
                int rowStart = y * stride;
                int destRowStart = y * width;
                for (int x = 0; x < width; x++) {
                    int src = rowStart + (x * 4);
                    int dest = destRowStart + x;

                    int b0;
                    int b1;
                    int b2;
                    int b3;
                    if (directBuffer != null) {
                        b0 = directBuffer.get(src) & 0xFF;
                        b1 = directBuffer.get(src + 1) & 0xFF;
                        b2 = directBuffer.get(src + 2) & 0xFF;
                        b3 = directBuffer.get(src + 3) & 0xFF;
                    } else {
                        b0 = data[src] & 0xFF;
                        b1 = data[src + 1] & 0xFF;
                        b2 = data[src + 2] & 0xFF;
                        b3 = data[src + 3] & 0xFF;
                    }

                    int argb;
                    switch (format) {
                        case FORMAT_RGBA_8888:
                            argb = (b3 << 24) | (b0 << 16) | (b1 << 8) | b2;
                            break;
                        case FORMAT_RGBX_8888:
                            argb = (0xFF << 24) | (b0 << 16) | (b1 << 8) | b2;
                            break;
                        case FORMAT_BGRA_8888:
                            argb = (b3 << 24) | (b2 << 16) | (b1 << 8) | b0;
                            break;
                        case FORMAT_BGRX_8888:
                            argb = (0xFF << 24) | (b2 << 16) | (b1 << 8) | b0;
                            break;
                        default:
                            argb = (b3 << 24) | (b0 << 16) | (b1 << 8) | b2;
                            break;
                    }
                    outPixels[dest] = argb;
                }
            }
        }

        public long frameId() {
            return frameId;
        }

        public long timestampNs() {
            return timestampNs;
        }

        private int byteLength() {
            return directBuffer != null ? directBuffer.remaining() : data.length;
        }

        private int pixelBytesHashCode() {
            if (data != null) {
                return Arrays.hashCode(data);
            }
            int len = directBuffer.remaining();
            int h = 1;
            for (int i = 0; i < len; i++) {
                h = 31 * h + directBuffer.get(i);
            }
            return h;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FrameData)) {
                return false;
            }
            FrameData that = (FrameData) o;
            return width == that.width
                    && height == that.height
                    && stride == that.stride
                    && format == that.format
                    && frameId == that.frameId
                    && timestampNs == that.timestampNs
                    && Objects.equals(captureGeneration, that.captureGeneration)
                    && asReadOnlyBuffer().equals(that.asReadOnlyBuffer());
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(width, height, stride, format, frameId, timestampNs,
                    captureGeneration);
            result = 31 * result + pixelBytesHashCode();
            return result;
        }

        @Override
        public String toString() {
            return "FrameData{"
                    + "width=" + width
                    + ", height=" + height
                    + ", stride=" + stride
                    + ", format=" + format
                    + ", frameId=" + frameId
                    + ", timestampNs=" + timestampNs
                    + ", bytes=" + byteLength()
                    + '}';
        }
    }
}
