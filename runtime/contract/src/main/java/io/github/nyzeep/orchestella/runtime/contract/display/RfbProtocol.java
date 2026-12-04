package io.github.nyzeep.orchestella.runtime.contract.display;

import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel.FrameData;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** RFB 3.8 decoder supporting Raw and optional ZRLE pixel encodings. */
final class RfbProtocol implements AutoCloseable {
    static final int MAX_EDGE = DisplayViewportBudget.MAX_EDGE;
    static final int MAX_PIXELS = (int) DisplayViewportBudget.MAX_PIXELS;
    static final int MAX_BYTES = (int) DisplayViewportBudget.MAX_BYTES;
    static final int MAX_RECTANGLES = 256;
    static final int MAX_NAME_BYTES = 4096;
    static final int MAX_CUT_TEXT_BYTES = 262_144;
    static final int ENCODING_EXTENDED_CLIPBOARD = -1063131698;
    private static final int CLIP_FORMAT_TEXT = 1 << 0;
    private static final int CLIP_ACTION_CAPS = 1 << 24;
    private static final int CLIP_ACTION_REQUEST = 1 << 25;
    private static final int CLIP_ACTION_PEEK = 1 << 26;
    private static final int CLIP_ACTION_NOTIFY = 1 << 27;
    private static final int CLIP_ACTION_PROVIDE = 1 << 28;
    private static final int CLIENT_EXT_CLIPBOARD_CAPS =
            CLIP_ACTION_CAPS
                    | CLIP_FORMAT_TEXT
                    | CLIP_ACTION_PROVIDE
                    | CLIP_ACTION_NOTIFY
                    | CLIP_ACTION_REQUEST
                    | CLIP_ACTION_PEEK;
    private static final int SLOT_COUNT = 3;
    private static final byte[] VERSION = ascii("RFB 003.008\n");
    private static final byte[] PIXEL_FORMAT = {
        32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0
    };

    @FunctionalInterface
    interface Sender {
        void send(byte[] bytes) throws IOException;
    }

    static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;

        Rejected(String message) {
            super(message);
        }
    }

    private final DataInputStream input;
    private final Sender sender;
    private final RfbZrleDecoder zrleDecoder;
    private final boolean extendedClipboardEnabled;
    private volatile int serverExtClipboardCaps;
    private volatile int serverMaxUnsolicitedTextBytes;
    private volatile String lastSentLocalClipboardText;
    private byte[][] slots = new byte[SLOT_COUNT][];
    private AtomicInteger[] slotPins = new AtomicInteger[] {
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger()
    };
    private final boolean[] syncNeeded = new boolean[SLOT_COUNT];
    private final int[] syncMinX = new int[SLOT_COUNT];
    private final int[] syncMinY = new int[SLOT_COUNT];
    private final int[] syncMaxX = new int[SLOT_COUNT];
    private final int[] syncMaxY = new int[SLOT_COUNT];
    private int activeSlot;
    private int lastPublishedSlot = -1;
    private byte[] rawRowBuffer = new byte[0];
    private boolean pixelsPublished;
    private boolean firstCompleteFramePending;
    private boolean frameDirtyValid;
    private int frameDirtyMinX;
    private int frameDirtyMinY;
    private int frameDirtyMaxX;
    private int frameDirtyMaxY;
    private final BitSet knownPixels = new BitSet();
    private int knownCount;
    private int width;
    private int height;
    private long pixelBytes;
    private long updates;
    private long rectangles;
    private long sizeGeneration;
    private long decodeNanos;
    private long fullFrameClones;
    private long slotAllocations;
    private long dirtySyncBytes;

    private RfbProtocol(
            DataInputStream input,
            Sender sender,
            int width,
            int height,
            boolean experimentalZrleEnabled,
            boolean extendedClipboardEnabled)
            throws IOException {
        this.input = input;
        this.sender = sender;
        this.extendedClipboardEnabled = extendedClipboardEnabled;
        resize(width, height);
        this.zrleDecoder = experimentalZrleEnabled ? new RfbZrleDecoder() : null;
    }

    static RfbProtocol negotiate(DataInputStream input, Sender sender, String token) throws IOException {
        return negotiate(input, sender, token, false, false);
    }

    static RfbProtocol negotiate(
            DataInputStream input, Sender sender, String token, boolean experimentalZrleEnabled)
            throws IOException {
        return negotiate(input, sender, token, experimentalZrleEnabled, false);
    }

    static RfbProtocol negotiate(
            DataInputStream input,
            Sender sender,
            String token,
            boolean experimentalZrleEnabled,
            boolean extendedClipboardEnabled)
            throws IOException {
        sender.send(ascii("ORCHESTELLA/DISPLAY 1 " + token + "\n"));
        if (!"ORCHESTELLA/DISPLAY READY 1\n".equals(readLine(input, 128))) {
            throw new Rejected("display authentication or relay readiness rejected");
        }
        byte[] version = new byte[12];
        input.readFully(version);
        if (!Arrays.equals(VERSION, version)) {
            throw new Rejected("RFB version must be 3.8");
        }
        sender.send(VERSION);
        int count = input.readUnsignedByte();
        if (count == 0) {
            discard(input, checkedLength(input.readInt(), MAX_NAME_BYTES, "security reason"));
            throw new Rejected("RFB security negotiation rejected");
        }
        if (count > 32) {
            throw new Rejected("RFB security type count exceeds limit");
        }
        boolean hasNone = false;
        for (int index = 0; index < count; index++) {
            hasNone |= input.readUnsignedByte() == 1;
        }
        if (!hasNone) {
            throw new Rejected("private authenticated RFB None security unavailable");
        }
        sender.send(new byte[] {1});
        if (input.readInt() != 0) {
            discard(input, checkedLength(input.readInt(), MAX_NAME_BYTES, "security reason"));
            throw new Rejected("RFB security result rejected");
        }
        sender.send(new byte[] {1}); // shared ClientInit
        int width = input.readUnsignedShort();
        int height = input.readUnsignedShort();
        dimensions(width, height);
        byte[] offeredFormat = new byte[16];
        input.readFully(offeredFormat);
        validateFormat(offeredFormat);
        discard(input, checkedLength(input.readInt(), MAX_NAME_BYTES, "desktop name"));
        byte[] setFormat = new byte[20];
        System.arraycopy(PIXEL_FORMAT, 0, setFormat, 4, PIXEL_FORMAT.length);
        sender.send(setFormat);
        sender.send(buildSetEncodings(experimentalZrleEnabled, extendedClipboardEnabled));
        return new RfbProtocol(
                input, sender, width, height, experimentalZrleEnabled, extendedClipboardEnabled);
    }

    private static byte[] buildSetEncodings(
            boolean experimentalZrleEnabled, boolean extendedClipboardEnabled) {
        int count = 2 + (experimentalZrleEnabled ? 1 : 0) + (extendedClipboardEnabled ? 1 : 0);
        byte[] message = new byte[4 + count * 4];
        message[0] = 2; // SetEncodings
        message[2] = (byte) (count >>> 8);
        message[3] = (byte) count;
        int offset = 4;
        if (experimentalZrleEnabled) {
            writeIntBe(message, offset, 16);
            offset += 4;
        }
        writeIntBe(message, offset, 0); // Raw
        offset += 4;
        writeIntBe(message, offset, -223); // DesktopSize
        offset += 4;
        if (extendedClipboardEnabled) {
            writeIntBe(message, offset, ENCODING_EXTENDED_CLIPBOARD);
        }
        return message;
    }

    /** Only a complete framebuffer whose every pixel came from decoded payload can be published. */
    boolean readMessage(Runnable beginUpdate) throws IOException {
        return readMessage(beginUpdate, null);
    }

    boolean readMessage(Runnable beginUpdate, Consumer<String> clipboardConsumer) throws IOException {
        int type = input.readUnsignedByte();
        if (type == 2) { // Bell: no pixel update and no additional update request
            return false;
        }
        if (type == 3) {
            beginUpdate.run();
            discard(input, 3);
            int length = input.readInt();
            if (length >= 0) {
                if (length > MAX_CUT_TEXT_BYTES) {
                    throw new Rejected("server cut text length exceeds limit");
                }
                byte[] raw = new byte[length];
                input.readFully(raw);
                if (clipboardConsumer != null) {
                    clipboardConsumer.accept(
                            normalizeLineEndings(new String(raw, StandardCharsets.ISO_8859_1)));
                }
                return false;
            }
            if (!extendedClipboardEnabled) {
                throw new Rejected("invalid server cut text length");
            }
            handleExtendedServerCutText(length, clipboardConsumer);
            return false;
        }
        if (type != 0) {
            throw new Rejected("unsupported RFB server message: " + type);
        }
        beginUpdate.run();
        input.readUnsignedByte();
        int count = input.readUnsignedShort();
        if (count > MAX_RECTANGLES) {
            throw new Rejected("rectangle count exceeds limit");
        }
        boolean hasPixels = false;
        boolean resized = false;
        long updateBytes = 0;
        for (int index = 0; index < count; index++) {
            int x = input.readUnsignedShort();
            int y = input.readUnsignedShort();
            int rectangleWidth = input.readUnsignedShort();
            int rectangleHeight = input.readUnsignedShort();
            int encoding = input.readInt();
            if (encoding == -223) {
                if (x != 0 || y != 0 || resized) {
                    throw new Rejected("invalid or repeated DesktopSize rectangle");
                }
                resize(rectangleWidth, rectangleHeight);
                hasPixels = false;
                resized = true;
            } else if (encoding == 0) {
                updateBytes = validatePixelRectangle(x, y, rectangleWidth, rectangleHeight, updateBytes, "Raw");
                readRaw(x, y, rectangleWidth, rectangleHeight);
                hasPixels = true;
            } else if (encoding == 16 && zrleDecoder != null) {
                updateBytes = validatePixelRectangle(x, y, rectangleWidth, rectangleHeight, updateBytes, "ZRLE");
                readZrle(x, y, rectangleWidth, rectangleHeight);
                hasPixels = true;
            } else {
                throw new Rejected("unsupported RFB encoding: " + encoding);
            }
            rectangles++;
        }
        updates++;
        return hasPixels && complete();
    }

    private long validatePixelRectangle(
            int x, int y, int rectangleWidth, int rectangleHeight, long updateBytes, String encodingName)
            throws Rejected {
        dimensions(rectangleWidth, rectangleHeight);
        if ((long) x + rectangleWidth > width || (long) y + rectangleHeight > height) {
            throw new Rejected(encodingName + " rectangle outside framebuffer");
        }
        long nextUpdateBytes = updateBytes + (long) rectangleWidth * rectangleHeight * 4;
        if (nextUpdateBytes > MAX_BYTES) {
            throw new Rejected("update pixel bytes exceed limit");
        }
        return nextUpdateBytes;
    }

    private void ensureWritablePixels(int x, int y, int rectangleWidth, int rectangleHeight) {
        if (!pixelsPublished) {
            return;
        }
        int nextSlot = -1;
        for (int offset = 1; offset < SLOT_COUNT; offset++) {
            int candidate = (activeSlot + offset) % SLOT_COUNT;
            if (candidate != lastPublishedSlot && slotPins[candidate].get() == 0) {
                nextSlot = candidate;
                break;
            }
        }
        boolean isFullFrame =
                x == 0 && y == 0 && rectangleWidth == width && rectangleHeight == height;
        if (nextSlot == -1) {
            nextSlot = (activeSlot + 1) % SLOT_COUNT;
            slots[nextSlot] = new byte[width * height * 4];
            slotPins[nextSlot] = new AtomicInteger();
            slotAllocations++;
            if (!isFullFrame) {
                System.arraycopy(slots[activeSlot], 0, slots[nextSlot], 0, width * height * 4);
                fullFrameClones++;
            }
            activeSlot = nextSlot;
            syncNeeded[activeSlot] = false;
            pixelsPublished = false;
            return;
        }
        if (slots[nextSlot] == null) {
            slots[nextSlot] = new byte[width * height * 4];
            slotAllocations++;
        }
        if (!isFullFrame && syncNeeded[nextSlot]) {
            int sx = syncMinX[nextSlot];
            int sy = syncMinY[nextSlot];
            int ex = syncMaxX[nextSlot];
            int ey = syncMaxY[nextSlot];
            boolean coveredByIncoming =
                    x <= sx && y <= sy && x + rectangleWidth >= ex && y + rectangleHeight >= ey;
            if (!coveredByIncoming) {
                int sw = ex - sx;
                int sh = ey - sy;
                int copyRowBytes = sw * 4;
                int strideBytes = width * 4;
                byte[] src = slots[activeSlot];
                byte[] dst = slots[nextSlot];
                for (int dy = 0; dy < sh; dy++) {
                    int offset = (sy + dy) * strideBytes + sx * 4;
                    System.arraycopy(src, offset, dst, offset, copyRowBytes);
                }
                dirtySyncBytes += (long) sh * copyRowBytes;
            }
        }
        activeSlot = nextSlot;
        syncNeeded[activeSlot] = false;
        pixelsPublished = false;
    }

    private void recordDecodedRect(int x, int y, int rectangleWidth, int rectangleHeight) {
        int endX = x + rectangleWidth;
        int endY = y + rectangleHeight;
        if (!frameDirtyValid) {
            frameDirtyMinX = x;
            frameDirtyMinY = y;
            frameDirtyMaxX = endX;
            frameDirtyMaxY = endY;
            frameDirtyValid = true;
        } else {
            if (x < frameDirtyMinX) frameDirtyMinX = x;
            if (y < frameDirtyMinY) frameDirtyMinY = y;
            if (endX > frameDirtyMaxX) frameDirtyMaxX = endX;
            if (endY > frameDirtyMaxY) frameDirtyMaxY = endY;
        }
        for (int s = 0; s < SLOT_COUNT; s++) {
            if (s == activeSlot) {
                continue;
            }
            if (!syncNeeded[s]) {
                syncNeeded[s] = true;
                syncMinX[s] = x;
                syncMinY[s] = y;
                syncMaxX[s] = endX;
                syncMaxY[s] = endY;
            } else {
                if (x < syncMinX[s]) syncMinX[s] = x;
                if (y < syncMinY[s]) syncMinY[s] = y;
                if (endX > syncMaxX[s]) syncMaxX[s] = endX;
                if (endY > syncMaxY[s]) syncMaxY[s] = endY;
            }
        }
    }

    private void resetFrameDirty() {
        frameDirtyValid = false;
        frameDirtyMinX = 0;
        frameDirtyMinY = 0;
        frameDirtyMaxX = 0;
        frameDirtyMaxY = 0;
    }

    private void markKnownRegion(int x, int y, int rectangleWidth, int rectangleHeight) {
        for (int dy = 0; dy < rectangleHeight; dy++) {
            int start = (y + dy) * width + x;
            int end = start + rectangleWidth;
            for (int missing = knownPixels.nextClearBit(start); missing < end;
                    missing = knownPixels.nextClearBit(missing + 1)) {
                knownCount++;
            }
            knownPixels.set(start, end);
        }
    }

    private void readRaw(int x, int y, int rectangleWidth, int rectangleHeight) throws IOException {
        long t0 = System.nanoTime();
        try {
            ensureWritablePixels(x, y, rectangleWidth, rectangleHeight);
            byte[] pixels = slots[activeSlot];
            int rowBytes = rectangleWidth * 4;
            if (rawRowBuffer.length < rowBytes) {
                rawRowBuffer = new byte[rowBytes];
            }
            for (int dy = 0; dy < rectangleHeight; dy++) {
                input.readFully(rawRowBuffer, 0, rowBytes);
                pixelBytes += rowBytes;
                int start = (y + dy) * width + x;
                for (int pixel = 0; pixel < rectangleWidth; pixel++) {
                    int source = pixel * 4;
                    int destination = (start + pixel) * 4;
                    pixels[destination] = rawRowBuffer[source + 2];
                    pixels[destination + 1] = rawRowBuffer[source + 1];
                    pixels[destination + 2] = rawRowBuffer[source];
                    pixels[destination + 3] = (byte) 255;
                }
            }
            markKnownRegion(x, y, rectangleWidth, rectangleHeight);
            recordDecodedRect(x, y, rectangleWidth, rectangleHeight);
        } finally {
            decodeNanos += System.nanoTime() - t0;
        }
    }

    private void readZrle(int x, int y, int rectangleWidth, int rectangleHeight) throws IOException {
        long t0 = System.nanoTime();
        try {
            ensureWritablePixels(x, y, rectangleWidth, rectangleHeight);
            byte[] pixels = slots[activeSlot];
            zrleDecoder.decodeRectangle(input, pixels, width, x, y, rectangleWidth, rectangleHeight);
            pixelBytes += (long) rectangleWidth * rectangleHeight * 4;
            markKnownRegion(x, y, rectangleWidth, rectangleHeight);
            recordDecodedRect(x, y, rectangleWidth, rectangleHeight);
        } finally {
            decodeNanos += System.nanoTime() - t0;
        }
    }

    private void resize(int newWidth, int newHeight) throws IOException {
        dimensions(newWidth, newHeight);
        width = newWidth;
        height = newHeight;
        slots = new byte[SLOT_COUNT][];
        slotPins = new AtomicInteger[] {
            new AtomicInteger(), new AtomicInteger(), new AtomicInteger()
        };
        slots[0] = new byte[width * height * 4];
        slotAllocations++;
        activeSlot = 0;
        lastPublishedSlot = -1;
        pixelsPublished = false;
        firstCompleteFramePending = true;
        resetFrameDirty();
        syncNeeded[0] = false;
        for (int s = 1; s < SLOT_COUNT; s++) {
            syncNeeded[s] = true;
            syncMinX[s] = 0;
            syncMinY[s] = 0;
            syncMaxX[s] = width;
            syncMaxY[s] = height;
        }
        knownPixels.clear();
        knownCount = 0;
        sizeGeneration++;
    }

    byte[] request() {
        return new byte[] {3, (byte) (complete() ? 1 : 0), 0, 0, 0, 0,
            (byte) (width >>> 8), (byte) width, (byte) (height >>> 8), (byte) height};
    }

    FrameData frame(long id, long timestampNs) {
        int dirtyX;
        int dirtyY;
        int dirtyW;
        int dirtyH;
        if (firstCompleteFramePending || !frameDirtyValid) {
            dirtyX = 0;
            dirtyY = 0;
            dirtyW = width;
            dirtyH = height;
            firstCompleteFramePending = false;
        } else {
            dirtyX = frameDirtyMinX;
            dirtyY = frameDirtyMinY;
            dirtyW = frameDirtyMaxX - frameDirtyMinX;
            dirtyH = frameDirtyMaxY - frameDirtyMinY;
        }
        resetFrameDirty();
        lastPublishedSlot = activeSlot;
        pixelsPublished = true;
        return FrameData.fromOwned(
                width, height, width * 4, FrameData.FORMAT_RGBA_8888, slots[activeSlot], id, timestampNs,
                dirtyX, dirtyY, dirtyW, dirtyH, slotPins[activeSlot]);
    }

    int width() { return width; }
    int height() { return height; }
    long pixelBytes() { return pixelBytes; }
    long updates() { return updates; }
    long rectangles() { return rectangles; }
    long sizeGeneration() { return sizeGeneration; }
    long decodeNanos() { return decodeNanos; }
    long fullFrameClones() { return fullFrameClones; }
    long slotAllocations() { return slotAllocations; }
    long dirtySyncBytes() { return dirtySyncBytes; }
    RfbZrleDecoder zrleDecoder() { return zrleDecoder; }
    private boolean complete() { return knownCount == width * height; }

    @Override
    public void close() {
        if (zrleDecoder != null) {
            zrleDecoder.close();
        }
    }

    private static void dimensions(int width, int height) throws Rejected {
        if (width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE
                || (long) width * height > MAX_PIXELS || (long) width * height * 4 > MAX_BYTES) {
            throw new Rejected("framebuffer or rectangle dimensions exceed limit");
        }
    }

    private static void validateFormat(byte[] format) throws Rejected {
        int bits = format[0] & 255;
        int depth = format[1] & 255;
        if ((bits != 8 && bits != 16 && bits != 32) || depth == 0 || depth > bits
                || (format[2] & 255) > 1 || (format[3] & 255) > 1) {
            throw new Rejected("invalid RFB server pixel format");
        }
        if (format[3] == 0) {
            return; // Server default can be indexed; SetPixelFormat explicitly replaces it.
        }
        long used = 0;
        int significant = 0;
        for (int component = 0; component < 3; component++) {
            int maximum = ((format[4 + component * 2] & 255) << 8) | (format[5 + component * 2] & 255);
            int shift = format[10 + component] & 255;
            if (maximum == 0 || (maximum & (maximum + 1)) != 0 || shift >= bits) {
                throw new Rejected("invalid RFB server color component");
            }
            long mask = (long) maximum << shift;
            if ((mask >>> bits) != 0 || (used & mask) != 0) {
                throw new Rejected("overlapping or out-of-range RFB color components");
            }
            used |= mask;
            significant += Integer.bitCount(maximum);
        }
        if (significant > depth) {
            throw new Rejected("RFB component depth exceeds pixel depth");
        }
    }

    private static int checkedLength(int length, int maximum, String label) throws Rejected {
        if (length < 0 || length > maximum) {
            throw new Rejected(label + " length exceeds limit");
        }
        return length;
    }

    private static void discard(DataInputStream input, int length) throws IOException {
        byte[] chunk = new byte[Math.min(length, 1024)];
        while (length > 0) {
            int count = Math.min(length, chunk.length);
            input.readFully(chunk, 0, count);
            length -= count;
        }
    }

    private static String readLine(DataInputStream input, int limit) throws IOException {
        StringBuilder line = new StringBuilder();
        while (line.length() < limit) {
            int next = input.read();
            if (next < 0) {
                throw new EOFException();
            }
            if (next > 127 || next == '\r' || (next < 32 && next != '\n')) {
                throw new Rejected("invalid display authentication response");
            }
            line.append((char) next);
            if (next == '\n') {
                return line.toString();
            }
        }
        throw new Rejected("display authentication response exceeds limit");
    }

    byte[] encodeClientCutText(String text) {
        if (text == null) {
            return null;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > MAX_CUT_TEXT_BYTES) {
            return null;
        }
        lastSentLocalClipboardText = text;
        int caps = serverExtClipboardCaps;
        if (extendedClipboardEnabled && (caps & CLIP_FORMAT_TEXT) != 0) {
            boolean canProvide = (caps & CLIP_ACTION_PROVIDE) != 0;
            boolean canNotify = (caps & CLIP_ACTION_NOTIFY) != 0;
            int maxUnsolicited = serverMaxUnsolicitedTextBytes;
            if (canProvide && maxUnsolicited >= utf8.length) {
                return encodeExtendedClipboardProvide(utf8);
            }
            if (canNotify) {
                return encodeExtendedClipboardNotify();
            }
            if (canProvide) {
                return encodeExtendedClipboardProvide(utf8);
            }
        }
        byte[] latin1 = text.getBytes(StandardCharsets.ISO_8859_1);
        byte[] packet = new byte[8 + latin1.length];
        packet[0] = 6; // ClientCutText
        writeIntBe(packet, 4, latin1.length);
        System.arraycopy(latin1, 0, packet, 8, latin1.length);
        return packet;
    }

    private void handleExtendedServerCutText(int signedLength, Consumer<String> clipboardConsumer)
            throws IOException {
        long absLen = -(long) signedLength;
        if (absLen < 4L || absLen > MAX_CUT_TEXT_BYTES + 4096L) {
            throw new Rejected("invalid extended server cut text length");
        }
        int flags = input.readInt();
        int payloadLen = (int) (absLen - 4L);
        byte[] payload = new byte[payloadLen];
        if (payloadLen > 0) {
            input.readFully(payload);
        }
        if ((flags & CLIP_ACTION_CAPS) != 0) {
            serverExtClipboardCaps = flags;
            if ((flags & CLIP_FORMAT_TEXT) != 0 && payload.length >= 4) {
                serverMaxUnsolicitedTextBytes = readIntBe(payload, 0);
            }
            sender.send(encodeExtendedClipboardCaps());
        } else if ((flags & CLIP_ACTION_NOTIFY) != 0 && (flags & CLIP_FORMAT_TEXT) != 0) {
            sender.send(encodeExtendedClipboardRequest());
        } else if ((flags & CLIP_ACTION_REQUEST) != 0 && (flags & CLIP_FORMAT_TEXT) != 0) {
            String cached = lastSentLocalClipboardText;
            if (cached != null) {
                byte[] utf8 = cached.getBytes(StandardCharsets.UTF_8);
                if (utf8.length <= MAX_CUT_TEXT_BYTES) {
                    sender.send(encodeExtendedClipboardProvide(utf8));
                }
            }
        } else if ((flags & CLIP_ACTION_PROVIDE) != 0 && (flags & CLIP_FORMAT_TEXT) != 0) {
            String text = decodeExtendedClipboardProvide(payload);
            if (clipboardConsumer != null) {
                clipboardConsumer.accept(text);
            }
        }
    }

    private static byte[] encodeExtendedClipboardCaps() {
        byte[] packet = new byte[16];
        packet[0] = 6; // ClientCutText
        writeIntBe(packet, 4, -8);
        writeIntBe(packet, 8, CLIENT_EXT_CLIPBOARD_CAPS);
        writeIntBe(packet, 12, MAX_CUT_TEXT_BYTES);
        return packet;
    }

    private static byte[] encodeExtendedClipboardRequest() {
        byte[] packet = new byte[12];
        packet[0] = 6; // ClientCutText
        writeIntBe(packet, 4, -4);
        writeIntBe(packet, 8, CLIP_ACTION_REQUEST | CLIP_FORMAT_TEXT);
        return packet;
    }

    private static byte[] encodeExtendedClipboardNotify() {
        byte[] packet = new byte[12];
        packet[0] = 6; // ClientCutText
        writeIntBe(packet, 4, -4);
        writeIntBe(packet, 8, CLIP_ACTION_NOTIFY | CLIP_FORMAT_TEXT);
        return packet;
    }

    private static byte[] encodeExtendedClipboardProvide(byte[] utf8) {
        byte[] uncompressed = new byte[4 + utf8.length + 1];
        writeIntBe(uncompressed, 0, utf8.length + 1);
        System.arraycopy(utf8, 0, uncompressed, 4, utf8.length);
        uncompressed[4 + utf8.length] = 0;
        byte[] compressed = deflateZlib(uncompressed);
        byte[] packet = new byte[12 + compressed.length];
        packet[0] = 6; // ClientCutText
        writeIntBe(packet, 4, -(4 + compressed.length));
        writeIntBe(packet, 8, CLIP_ACTION_PROVIDE | CLIP_FORMAT_TEXT);
        System.arraycopy(compressed, 0, packet, 12, compressed.length);
        return packet;
    }

    private static String decodeExtendedClipboardProvide(byte[] compressed) throws Rejected {
        if (compressed.length == 0) {
            throw new Rejected("empty extended server cut text payload");
        }
        int maxDecompressed = MAX_CUT_TEXT_BYTES + 16;
        byte[] inflated = inflateZlibBounded(compressed, maxDecompressed);
        if (inflated.length < 4) {
            throw new Rejected("truncated extended server cut text payload");
        }
        int textLen = readIntBe(inflated, 0);
        if (textLen < 0 || 4L + textLen > inflated.length) {
            throw new Rejected("invalid extended server cut text length");
        }
        int actualLen = textLen;
        if (actualLen > 0 && inflated[4 + actualLen - 1] == 0) {
            actualLen--;
        }
        if (actualLen > MAX_CUT_TEXT_BYTES) {
            throw new Rejected("extended server cut text exceeds limit");
        }
        return normalizeLineEndings(new String(inflated, 4, actualLen, StandardCharsets.UTF_8));
    }

    private static byte[] deflateZlib(byte[] uncompressed) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, false);
        try {
            deflater.setInput(uncompressed);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(uncompressed.length + 32, 4096));
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int produced = deflater.deflate(buf);
                if (produced > 0) {
                    out.write(buf, 0, produced);
                } else if (deflater.needsInput()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] inflateZlibBounded(byte[] compressed, int maxBytes) throws Rejected {
        Inflater inflater = new Inflater(false);
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(compressed.length * 2, 4096));
            byte[] buf = new byte[4096];
            long total = 0;
            while (!inflater.finished()) {
                int produced;
                try {
                    produced = inflater.inflate(buf);
                } catch (DataFormatException failed) {
                    throw new Rejected("corrupt extended server cut text stream");
                }
                if (produced > 0) {
                    total += produced;
                    if (total > maxBytes) {
                        throw new Rejected("extended server cut text exceeds decompressed limit");
                    }
                    out.write(buf, 0, produced);
                } else if (inflater.needsDictionary()) {
                    throw new Rejected("extended server cut text requires dictionary");
                } else if (inflater.needsInput()) {
                    throw new Rejected("truncated extended server cut text stream");
                } else {
                    throw new Rejected("extended server cut text inflater stalled");
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static String normalizeLineEndings(String text) {
        return text.indexOf('\r') >= 0 ? text.replace("\r\n", "\n") : text;
    }

    private static void writeIntBe(byte[] dst, int offset, int value) {
        dst[offset] = (byte) (value >>> 24);
        dst[offset + 1] = (byte) (value >>> 16);
        dst[offset + 2] = (byte) (value >>> 8);
        dst[offset + 3] = (byte) value;
    }

    private static int readIntBe(byte[] src, int offset) {
        return ((src[offset] & 0xFF) << 24)
                | ((src[offset + 1] & 0xFF) << 16)
                | ((src[offset + 2] & 0xFF) << 8)
                | (src[offset + 3] & 0xFF);
    }

    int serverMaxUnsolicitedTextBytes() {
        return serverMaxUnsolicitedTextBytes;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
