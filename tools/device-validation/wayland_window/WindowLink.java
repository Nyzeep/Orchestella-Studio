// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** One request in flight. Never carry a delta base across a socket boundary. */
final class WindowLink {
    static final int WIDTH = 800, HEIGHT = 448, STRIDE = WIDTH * 3;
    private final DataInputStream in;
    private final DataOutputStream out;
    final String id;
    static final int TW = 80, TH = 32, TILES = WIDTH * HEIGHT / (TW * TH), TILE_BYTES = 1 + TW * TH * 3;
    private final Mac mac;
    private boolean direct;
    private int seq;
    private int last;
    private byte[] base;
    private byte[] next;
    private byte[] tileBuffer;

    /** Manual transitions wait for earlier edits. Focus loss never replays input. */
    static final class Commands {
        private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(64);
        private boolean transition;
        private int pending;
        private Selector waiting;

        static boolean reconnect(String command) {
            return "reconnect".equals(command) || "mode".equals(command);
        }

        synchronized boolean offer(String command) {
            if (transition || !queue.offer(command)) return false;
            transition = reconnect(command) || "quit".equals(command);
            if (!transition) pending++;
            if (waiting != null) waiting.wakeup();
            return true;
        }

        String take() throws InterruptedException { return queue.take(); }

        /** No request is outstanding here. Readability means EOF or an unsolicited reply. */
        String await(SocketChannel peer, Selector idle) throws InterruptedException, IOException {
            String command = queue.poll();
            if (command != null) return command;
            peer.configureBlocking(false);
            SelectionKey key = peer.register(idle, SelectionKey.OP_READ);
            try {
                synchronized (this) { waiting = idle; }
                while ((command = queue.poll()) == null) {
                    if (idle.select() != 0 || !key.isValid()) throw new IOException("idle disconnect");
                    if (Thread.interrupted()) throw new InterruptedException();
                }
                return command;
            } finally {
                synchronized (this) { waiting = null; }
                key.cancel();
                idle.selectNow(); // process deregistration before restoring the blocking socket streams
                idle.selectedKeys().clear();
                if (peer.isOpen()) peer.configureBlocking(true);
            }
        }

        synchronized void confirmed() {
            if (pending == 0) throw new IllegalStateException("unexpected confirmation");
            pending--;
        }

        synchronized boolean cancel() {
            boolean uncertain = pending > 0;
            pending = 0;
            transition = false;
            queue.clear();
            queue.offer("cancel");
            if (waiting != null) waiting.wakeup();
            return uncertain;
        }

        synchronized void begin() {
            queue.remove("cancel");
        }
    }

    static String hex(byte[] data) {
        StringBuilder result = new StringBuilder();
        for (byte value : data) {
            result.append(Character.forDigit((value & 255) >>> 4, 16));
            result.append(Character.forDigit(value & 15, 16));
        }
        return result.toString();
    }

    static byte[] digest(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    WindowLink(Socket socket, byte[] key, int floor) throws IOException {
        socket.setSoTimeout(12000);
        socket.setTcpNoDelay(true);
        in = new DataInputStream(socket.getInputStream());
        out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        last = floor;
        byte[] nonce = new byte[64], response = new byte[32];
        new SecureRandom().nextBytes(nonce);
        out.write(nonce, 0, 32);
        out.flush();
        in.readFully(nonce, 32, 32);
        in.readFully(response);
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((byte)'G');
            if (!MessageDigest.isEqual(response, mac.doFinal(nonce))) throw new IOException("unknown guest");
            mac.update((byte)'H');
            out.write(mac.doFinal(nonce));
            mac.update("notes-v2".getBytes(StandardCharsets.US_ASCII));
            mac.init(new SecretKeySpec(mac.doFinal(nonce), "HmacSHA256"));
            out.flush();
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
        id = hex(digest(nonce)).substring(0, 16);
    }

    /** Borrowed until the next request. Only payloadBytes bytes belong to this authenticated frame. */
    static final class Frame {
        final int gen, seq, top, rows, payloadBytes;
        final byte[] rgb, payload;
        final String imageHash, wireTag;
        final long received, decoded;
        final boolean direct;

        private Frame(int gen, int seq, int top, int rows, byte[] rgb, byte[] payload,
                      String imageHash, String wireTag, long received) {
            this.gen = gen;
            this.seq = seq;
            this.top = top;
            this.rows = rows;
            this.rgb = rgb;
            this.payload = payload;
            this.imageHash = imageHash;
            this.wireTag = wireTag;
            this.received = received;
            this.direct = wireTag != null;
            this.payloadBytes = direct ? rows * TILE_BYTES : payload.length;
            this.decoded = System.nanoTime();
        }

        String receipt(String session, String command, long sent, String reconstruction) {
            String wire = direct ? wireTag : hex(digest(payload));
            String image = direct ? reconstruction : imageHash;
            return session + " " + seq + " " + gen + " " + command.split(" ")[0] + " "
                    + top + " " + rows + " " + image + " " + wire + " " + sent + " " + received;
        }
    }

    static byte[] decode(byte[] base, int top, int rows, byte[] compressed, byte[] expected)
            throws IOException {
        return decode(base, top, rows, compressed, expected, new byte[HEIGHT * STRIDE]);
    }

    private static byte[] decode(byte[] base, int top, int rows, byte[] compressed, byte[] expected,
                                 byte[] rgb) throws IOException {
        if (top < 0 || rows < 1 || rows > HEIGHT || top > HEIGHT - rows
                || (base == null ? rows != HEIGHT : base.length != HEIGHT * STRIDE))
            throw new IOException("invalid damage rectangle");
        if (base != null) System.arraycopy(base, 0, rgb, 0, base.length);
        Inflater decoder = new Inflater();
        try {
            decoder.setInput(compressed);
            int n = decoder.inflate(rgb, top * STRIDE, rows * STRIDE);
            if (n != rows * STRIDE || !decoder.finished() || decoder.getRemaining() != 0
                    || !MessageDigest.isEqual(digest(rgb), expected))
                throw new IOException("invalid or stale pixels");
        } catch (DataFormatException e) {
            throw new IOException(e);
        } finally {
            decoder.end();
        }
        return rgb;
    }

    static void validateTiles(int count, byte[] tiles, boolean first) throws IOException {
        validateTiles(count, tiles, tiles.length, first);
    }

    static void validateTiles(int count, byte[] tiles, int length, boolean first) throws IOException {
        if (count < 1 || count > TILES || (first && count != TILES)
                || length != count * TILE_BYTES || length > tiles.length)
            throw new IOException("invalid tile count");
        int last = -1;
        for (int i = 0; i < length; i += TILE_BYTES) {
            int index = tiles[i] & 255;
            if (index <= last || index >= TILES) throw new IOException("invalid tile order");
            last = index;
        }
    }

    Frame request(String command) throws IOException {
        byte[] text = command.getBytes(StandardCharsets.UTF_8);
        if (seq == 0) {
            direct = "focus direct".equals(command);
            if (!direct && !"focus".equals(command)) throw new IOException("first command");
        } else if (command.startsWith("focus")) throw new IOException("nested focus");
        if (text.length < 1 || text.length > 1024) throw new IOException("invalid command");
        byte[] request = ByteBuffer.allocate(8 + text.length).putInt(++seq).putInt(text.length).put(text).array();
        mac.update((byte)'Q');
        out.write(request);
        out.write(mac.doFinal(request));
        out.flush();

        byte[] header = new byte[20];
        in.readFully(header);
        ByteBuffer values = ByteBuffer.wrap(header);
        if (values.getInt() != seq) throw new IOException("wrong request");
        int gen = values.getInt(), top = values.getInt(), rows = values.getInt(), size = values.getInt();
        boolean quit = "quit".equals(command);
        if (quit) {
            if ((gen | top | rows | size) != 0) throw new IOException("invalid quit");
        } else {
            if (gen <= last || gen > 1024 || (seq > 1 && gen != last + 1))
                throw new IOException("wrong generation");
            if (size < 1 || size > HEIGHT * STRIDE + 4096) throw new IOException("invalid payload");
            if (direct && (top != 0 || rows < 1 || rows > TILES || size != rows * TILE_BYTES))
                throw new IOException("invalid tiles");
        }
        byte[] hash = new byte[direct || quit ? 0 : 32], tag = new byte[32];
        if (direct && tileBuffer == null) tileBuffer = new byte[TILES * TILE_BYTES];
        byte[] encoded = direct ? tileBuffer : new byte[size];
        in.readFully(hash);
        in.readFully(encoded, 0, size);
        in.readFully(tag);
        long received = System.nanoTime();
        mac.update((byte)'R');
        mac.update(header);
        mac.update(hash);
        mac.update(encoded, 0, size);
        if (!MessageDigest.isEqual(tag, mac.doFinal())) throw new IOException("invalid reply tag");
        if (quit) return null;
        if (direct) {
            validateTiles(rows, encoded, size, seq == 1);
            last = gen;
            return new Frame(gen, seq, 0, rows, null, encoded, null, hex(tag), received);
        }
        if (next == null) next = new byte[HEIGHT * STRIDE];
        byte[] rgb = decode(base, top, rows, encoded, hash, next);
        next = base == null ? new byte[HEIGHT * STRIDE] : base;
        base = rgb;
        last = gen;
        return new Frame(gen, seq, top, rows, rgb, encoded, hex(hash), null, received);
    }
}
