package io.github.nyzeep.orchestella.runtime.contract.display;

import static org.junit.Assert.*;

import io.github.nyzeep.orchestella.runtime.contract.BridgeControl;
import io.github.nyzeep.orchestella.runtime.contract.DisplayChannel;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import org.junit.Test;

/** Unit tests for RFC 6143 ServerCutText/ClientCutText and ExtendedClipboard (-1063131698). */
public final class RfbClipboardSyncTest {
    private static final String TOKEN = "b".repeat(64);
    private static final int EXT_CLIP_ENCODING = -1063131698;
    private static final int FORMAT_TEXT = 1 << 0;
    private static final int ACTION_CAPS = 1 << 24;
    private static final int ACTION_REQUEST = 1 << 25;
    private static final int ACTION_PEEK = 1 << 26;
    private static final int ACTION_NOTIFY = 1 << 27;
    private static final int ACTION_PROVIDE = 1 << 28;
    private static final int ALL_TEXT_CAPS =
            ACTION_CAPS | FORMAT_TEXT | ACTION_PROVIDE | ACTION_NOTIFY | ACTION_REQUEST | ACTION_PEEK;

    @Test(timeout = 5000)
    public void standardRfc6143Latin1ClipboardRoundtripAndCrLfNormalization() throws Exception {
        try (ClipWire wire = new ClipWire(new RfbDisplayChannel.Options(8, 1000, 1000, false, false))) {
            assertFalse(wire.channel.sendClipboardText("before-connect"));
            wire.connectAndCompleteFirstFrame(false, false);

            // Incoming RFC 6143 Latin-1 ServerCutText with CRLF
            byte[] latin1In = "caf\u00e9\r\nline2".getBytes(StandardCharsets.ISO_8859_1);
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(latin1In.length);
            wire.out.write(latin1In);
            wire.out.flush();
            assertEquals("caf\u00e9\nline2", wire.nextClipboard());

            // Outgoing RFC 6143 Latin-1 ClientCutText
            assertTrue(wire.channel.sendClipboardText("hello latin1 \u00e9"));
            assertEquals(6, wire.in.readUnsignedByte());
            assertEquals(0, wire.in.readUnsignedByte());
            assertEquals(0, wire.in.readUnsignedShort());
            int sentLen = wire.in.readInt();
            byte[] sentBytes = new byte[sentLen];
            wire.in.readFully(sentBytes);
            assertEquals("hello latin1 \u00e9", new String(sentBytes, StandardCharsets.ISO_8859_1));
        }
    }

    @Test(timeout = 5000)
    public void extendedClipboardCapsUtf8ProvideNotifyRequestAndNeatvncFraming() throws Exception {
        RfbDisplayChannel.Options opts = new RfbDisplayChannel.Options(8, 1000, 1000, true, true);
        assertTrue(opts.experimentalZrleEnabled());
        assertTrue(opts.extendedClipboardEnabled());
        try (ClipWire wire = new ClipWire(opts)) {
            wire.connectAndCompleteFirstFrame(true, true);

            // 1. Server sends CAPS -> client replies with CAPS + maxUnsolicitedSize (256 KiB)
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-8);
            wire.out.writeInt(ALL_TEXT_CAPS);
            wire.out.writeInt(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES);
            wire.out.flush();

            assertEquals(6, wire.in.readUnsignedByte());
            wire.in.readFully(new byte[3]);
            assertEquals(-8, wire.in.readInt());
            assertEquals(ALL_TEXT_CAPS, wire.in.readInt());
            assertEquals(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES, wire.in.readInt());

            // 2. Server sends standard ExtendedClipboard PROVIDE (nlen = utf8.length + 1 with NUL)
            String incoming1 = "\u4f60\u597d\u4e16\u754c\ud83d\ude80\r\nOrchestella";
            byte[] utf8In1 = incoming1.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream provideBuf1 = new ByteArrayOutputStream();
            DataOutputStream provideOut1 = new DataOutputStream(provideBuf1);
            provideOut1.writeInt(utf8In1.length + 1);
            provideOut1.write(utf8In1);
            provideOut1.writeByte(0);
            byte[] compressed1 = zlibCompress(provideBuf1.toByteArray());
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-(4 + compressed1.length));
            wire.out.writeInt(ACTION_PROVIDE | FORMAT_TEXT);
            wire.out.write(compressed1);
            wire.out.flush();
            assertEquals("\u4f60\u597d\u4e16\u754c\ud83d\ude80\nOrchestella", wire.nextClipboard());

            // 3. Server sends neatvnc variant PROVIDE (nlen = utf8.length with trailing NUL byte)
            String incoming2 = "\u4e2d\u6587\u526a\u8d34\u677f\u2728";
            byte[] utf8In2 = incoming2.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream provideBuf2 = new ByteArrayOutputStream();
            DataOutputStream provideOut2 = new DataOutputStream(provideBuf2);
            provideOut2.writeInt(utf8In2.length);
            provideOut2.write(utf8In2);
            provideOut2.writeByte(0);
            byte[] compressed2 = zlibCompress(provideBuf2.toByteArray());
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-(4 + compressed2.length));
            wire.out.writeInt(ACTION_PROVIDE | FORMAT_TEXT);
            wire.out.write(compressed2);
            wire.out.flush();
            assertEquals("\u4e2d\u6587\u526a\u8d34\u677f\u2728", wire.nextClipboard());

            // 4. Server sends NOTIFY -> client responds with REQUEST
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-4);
            wire.out.writeInt(ACTION_NOTIFY | FORMAT_TEXT);
            wire.out.flush();

            assertEquals(6, wire.in.readUnsignedByte());
            wire.in.readFully(new byte[3]);
            assertEquals(-4, wire.in.readInt());
            assertEquals(ACTION_REQUEST | FORMAT_TEXT, wire.in.readInt());

            // 5. Client sends UTF-8 clipboard text -> encoded as ExtendedClipboard PROVIDE matching neatvnc
            String outgoing = "\u53cc\u5411\u526a\u8d34\u677f\u540c\u6b65\ud83d\udccb\u2728";
            assertTrue(wire.channel.sendClipboardText(outgoing));
            byte[] inflatedOut = wire.readExtendedProvide();
            DataInputStream dis = new DataInputStream(new java.io.ByteArrayInputStream(inflatedOut));
            int nlen = dis.readInt();
            byte[] expectedUtf8 = outgoing.getBytes(StandardCharsets.UTF_8);
            assertEquals(expectedUtf8.length + 1, nlen);
            byte[] payloadBytes = new byte[expectedUtf8.length];
            dis.readFully(payloadBytes);
            assertArrayEquals(expectedUtf8, payloadBytes);
            assertEquals(0, dis.readUnsignedByte());

            // 6. Server sends ACTION_REQUEST -> client resends cached local clipboard PROVIDE
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-4);
            wire.out.writeInt(ACTION_REQUEST | FORMAT_TEXT);
            wire.out.flush();
            byte[] resent = wire.readExtendedProvide();
            assertArrayEquals(inflatedOut, resent);
        }
    }

    @Test(timeout = 5000)
    public void enforces256KiBCapAndRejectsZlibBombWithoutLeakingPlaintext() throws Exception {
        final String secret = "TOP_SECRET_CLIPBOARD_MARKER_998877";
        RfbDisplayChannel.Options opts = new RfbDisplayChannel.Options(8, 1000, 1000, false, true);

        // Outgoing boundary: exact 256 KiB allowed, 256 KiB + 1 rejected without sending
        try (ClipWire wire = new ClipWire(opts)) {
            wire.connectAndCompleteFirstFrame(false, true);
            assertFalse(wire.channel.sendClipboardText(null));
            String maxText = "a".repeat(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES);
            String overText = secret + "a".repeat(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES);
            assertFalse(wire.channel.sendClipboardText(overText));
            assertEquals(0, wire.in.available());
            assertTrue(wire.channel.sendClipboardText(maxText));
            assertEquals(6, wire.in.readUnsignedByte());
            wire.in.readFully(new byte[3]);
            assertEquals(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES, wire.in.readInt());
            byte[] drained = new byte[BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES];
            wire.in.readFully(drained);
            assertFalse(wire.channel.message().contains(secret));
        }

        // Incoming zlib bomb (> 256 KiB decompressed from tiny compressed payload) rejected without plaintext leak
        try (ClipWire wire = new ClipWire(opts)) {
            wire.connectAndCompleteFirstFrame(false, true);
            byte[] bombUncompressed = new byte[4 + 512 * 1024];
            byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
            bombUncompressed[0] = 0;
            bombUncompressed[1] = 0x08;
            bombUncompressed[2] = 0;
            bombUncompressed[3] = 0; // nlen = 524288
            System.arraycopy(secretBytes, 0, bombUncompressed, 4, secretBytes.length);
            byte[] compressedBomb = zlibCompress(bombUncompressed);
            assertTrue("Bomb should be small when compressed", compressedBomb.length < 4096);

            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(-(4 + compressedBomb.length));
            wire.out.writeInt(ACTION_PROVIDE | FORMAT_TEXT);
            wire.out.write(compressedBomb);
            wire.out.flush();

            wire.awaitError();
            assertTrue(wire.clipboards.isEmpty());
            assertFalse("Error message must never contain clipboard plaintext",
                    wire.channel.message().contains(secret));
            assertFalse("History must never contain clipboard plaintext",
                    wire.channel.history().toString().contains(secret));
        }

        // Incoming oversized Latin-1 ServerCutText (> 256 KiB) rejected
        try (ClipWire wire = new ClipWire(opts)) {
            wire.connectAndCompleteFirstFrame(false, true);
            wire.out.write(new byte[] {3, 0, 0, 0});
            wire.out.writeInt(BridgeControl.MAX_CLIPBOARD_PAYLOAD_BYTES + 1);
            wire.out.flush();
            wire.awaitError();
            assertTrue(wire.clipboards.isEmpty());
        }
    }

    private static byte[] zlibCompress(byte[] input) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION, false);
        try {
            deflater.setInput(input);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) {
                    out.write(buf, 0, n);
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] zlibInflate(byte[] compressed) throws Exception {
        Inflater inflater = new Inflater(false);
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n > 0) {
                    out.write(buf, 0, n);
                } else if (inflater.needsInput()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }

    private static final class ClipWire implements AutoCloseable {
        final PipedInputStream clientInput = new PipedInputStream(512 * 1024);
        final PipedOutputStream serverOutput = new PipedOutputStream(clientInput);
        final PipedInputStream serverInput = new PipedInputStream(512 * 1024);
        final PipedOutputStream clientOutput = new PipedOutputStream(serverInput);
        final DataInputStream in = new DataInputStream(serverInput);
        final DataOutputStream out = new DataOutputStream(serverOutput);
        final BlockingQueue<DisplayChannel.FrameData> frames = new LinkedBlockingQueue<>();
        final BlockingQueue<String> clipboards = new LinkedBlockingQueue<>();
        final BlockingQueue<RfbDisplayChannel.StateChange> states = new LinkedBlockingQueue<>();
        final RfbDisplayChannel channel;

        ClipWire(RfbDisplayChannel.Options options) throws IOException {
            channel = new RfbDisplayChannel(
                    () -> new RfbDisplayChannel.Streams(clientInput, clientOutput),
                    TOKEN,
                    RfbDisplayChannel.InputCapabilities.NONE,
                    options);
            channel.registerFrameListener(frames::add);
            channel.registerClipboardListener(clipboards::add);
            channel.addStateListener((s, m) -> states.add(new RfbDisplayChannel.StateChange(s, m, 0)));
        }

        void connectAndCompleteFirstFrame(boolean expectZrle, boolean expectExtClip) throws Exception {
            assertTrue(channel.connect());
            assertEquals("ORCHESTELLA/DISPLAY 1 " + TOKEN + "\n", readLine());
            out.write("ORCHESTELLA/DISPLAY READY 1\nRFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            byte[] ver = new byte[12];
            in.readFully(ver);
            out.write(new byte[] {1, 1});
            out.flush();
            assertEquals(1, in.readUnsignedByte());
            out.writeInt(0);
            out.flush();
            assertEquals(1, in.readUnsignedByte());
            // ServerInit 1x1
            out.writeShort(1);
            out.writeShort(1);
            out.write(new byte[] {32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0});
            out.writeInt(0);
            out.flush();
            // SetPixelFormat
            in.readFully(new byte[20]);
            // SetEncodings
            assertEquals(2, in.readUnsignedByte());
            assertEquals(0, in.readUnsignedByte());
            int count = in.readUnsignedShort();
            int[] encodings = new int[count];
            for (int i = 0; i < count; i++) {
                encodings[i] = in.readInt();
            }
            int[] expected;
            if (expectZrle && expectExtClip) {
                expected = new int[] {16, 0, -223, EXT_CLIP_ENCODING};
            } else if (expectZrle) {
                expected = new int[] {16, 0, -223};
            } else if (expectExtClip) {
                expected = new int[] {0, -223, EXT_CLIP_ENCODING};
            } else {
                expected = new int[] {0, -223};
            }
            assertArrayEquals(expected, encodings);
            // FramebufferUpdateRequest (non-incremental)
            in.readFully(new byte[10]);
            // Complete 1x1 raw frame
            out.write(new byte[] {0, 0, 0, 1});
            out.writeShort(0);
            out.writeShort(0);
            out.writeShort(1);
            out.writeShort(1);
            out.writeInt(0);
            out.write(new byte[] {0, 0, (byte) 255, 0});
            out.flush();
            assertNotNull(frames.poll(2, TimeUnit.SECONDS));
            // Incremental FramebufferUpdateRequest
            in.readFully(new byte[10]);
        }

        byte[] readExtendedProvide() throws Exception {
            assertEquals(6, in.readUnsignedByte());
            in.readFully(new byte[3]);
            int negLen = in.readInt();
            assertTrue("Expected negative length for ExtendedClipboard PROVIDE", negLen < -4);
            int flags = in.readInt();
            assertEquals(ACTION_PROVIDE | FORMAT_TEXT, flags);
            byte[] compressed = new byte[(-negLen) - 4];
            in.readFully(compressed);
            return zlibInflate(compressed);
        }

        String nextClipboard() throws InterruptedException {
            String value = clipboards.poll(2, TimeUnit.SECONDS);
            assertNotNull("Expected clipboard update", value);
            return value;
        }

        void awaitError() throws InterruptedException {
            RfbDisplayChannel.StateChange change;
            do {
                change = states.poll(2, TimeUnit.SECONDS);
                assertNotNull("Expected ERROR state", change);
            } while (change.state() != DisplayChannel.ConnectionState.ERROR);
        }

        private String readLine() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int b; (b = in.read()) != -1;) {
                bytes.write(b);
                if (b == '\n') {
                    return bytes.toString(StandardCharsets.US_ASCII);
                }
            }
            throw new IOException("EOF");
        }

        @Override
        public void close() {
            channel.close();
            try {
                in.close();
                out.close();
            } catch (IOException ignored) {
            }
        }
    }
}
