// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r03window;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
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
    private int seq;
    private int last;
    private byte[] base;
    private byte[] next = new byte[HEIGHT * STRIDE];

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
        out = new DataOutputStream(socket.getOutputStream());
        last = floor;
        byte[] nonce = new byte[64], response = new byte[32];
        new SecureRandom().nextBytes(nonce);
        out.write(nonce, 0, 32);
        out.flush();
        in.readFully(nonce, 32, 32);
        in.readFully(response);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((byte)'G');
            if (!MessageDigest.isEqual(response, mac.doFinal(nonce))) throw new IOException("unknown guest");
            mac.update((byte)'H');
            out.write(mac.doFinal(nonce));
            out.flush();
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
        id = hex(digest(nonce)).substring(0, 16);
    }

    static final class Frame {
        final int gen, seq, top, rows;
        final byte[] rgb, compressed;
        final String hash;
        final long received;

        Frame(int gen, int seq, int top, int rows, byte[] rgb, byte[] compressed,
              String hash, long received) {
            this.gen = gen;
            this.seq = seq;
            this.top = top;
            this.rows = rows;
            this.rgb = rgb;
            this.compressed = compressed;
            this.hash = hash;
            this.received = received;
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

    Frame request(String command) throws IOException {
        byte[] text = command.getBytes(StandardCharsets.UTF_8);
        if (text.length < 1 || text.length > 1024 || (seq == 0 && !"focus".equals(command)))
            throw new IOException("invalid command");
        out.writeInt(++seq);
        out.writeInt(text.length);
        out.write(text);
        out.flush();
        if (in.readInt() != seq) throw new IOException("wrong request");
        int gen = in.readInt();
        if ("quit".equals(command) && gen == 0) return null;
        if (gen <= last || gen > 1024 || (seq > 1 && gen != last + 1))
            throw new IOException("wrong generation");
        int top = in.readInt(), rows = in.readInt(), size = in.readInt();
        if (size < 1 || size > HEIGHT * STRIDE + 4096) throw new IOException("invalid payload");
        byte[] hash = new byte[32], encoded = new byte[size];
        in.readFully(hash);
        in.readFully(encoded);
        long received = System.nanoTime();
        byte[] rgb = decode(base, top, rows, encoded, hash, next);
        next = base == null ? new byte[HEIGHT * STRIDE] : base;
        base = rgb;
        last = gen;
        return new Frame(gen, seq, top, rows, rgb, encoded, hex(hash), received);
    }
}
