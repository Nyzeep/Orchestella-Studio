// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.Deflater;

/** Desktop peer for a real headless compositor. No Android presentation claims. */
public final class WindowLinkTest {
    private static void reject(byte[] base, int y, int height, byte[] data, byte[] digest) {
        try {
            WindowLink.decode(base, y, height, data, digest);
            throw new AssertionError("accepted corrupt frame");
        } catch (IOException expected) {
            // Expected.
        }
    }

    private static void checkDecode() throws IOException {
        byte[] two = new byte[WindowLink.TILE_BYTES * 2];
        two[WindowLink.TILE_BYTES] = (byte)(WindowLink.TILES - 1);
        WindowLink.validateTiles(2, two, false);
        for (int id : new int[]{0, WindowLink.TILES, 255}) {
            two[WindowLink.TILE_BYTES] = (byte)id;
            try {
                WindowLink.validateTiles(2, two, false);
                throw new AssertionError("accepted invalid tile");
            } catch (IOException expected) {}
        }
        for (int count : new int[]{-1, 0, 2, Integer.MAX_VALUE, WindowLink.TILES}) {
            try {
                WindowLink.validateTiles(count, two, true);
                throw new AssertionError("accepted incomplete first frame");
            } catch (IOException expected) {}
        }
        byte[] base = new byte[WindowLink.STRIDE * WindowLink.HEIGHT];
        byte[] expected = base.clone();
        expected[0] = 7;
        byte[] hash = WindowLink.digest(expected);
        Deflater deflater = new Deflater();
        deflater.setInput(expected, 0, WindowLink.STRIDE);
        deflater.finish();
        byte[] data = new byte[4096];
        byte[] row = Arrays.copyOf(data, deflater.deflate(data));
        deflater.end();
        if (!Arrays.equals(WindowLink.decode(base, 0, 1, row, hash), expected) || base[0] != 0)
            throw new AssertionError("reassembly");
        reject(null, 0, 1, row, hash);
        reject(base, Integer.MAX_VALUE, 1, row, hash);
        reject(base, 0, Integer.MAX_VALUE, row, hash);
        reject(base, 0, 1, Arrays.copyOf(row, row.length - 1), hash);
        reject(base, 0, 1, Arrays.copyOf(row, row.length + 1), hash);
        reject(base, 0, 2, row, hash);
        reject(base, 0, 1, row, WindowLink.digest(base));
        base[base.length - 1] = 1;
        reject(base, 0, 1, row, hash);
    }

    private static String reassemble(byte[] rgb, byte[] tiles) {
        for (int pos = 0; pos < tiles.length;) {
            int tile = tiles[pos++] & 255, columns = WindowLink.WIDTH / WindowLink.TW;
            int x = (tile % columns) * WindowLink.TW, y = (tile / columns) * WindowLink.TH;
            for (int row = y; row < y + WindowLink.TH; row++) {
                System.arraycopy(tiles, pos, rgb, row * WindowLink.STRIDE + 3*x, WindowLink.TW * 3);
                pos += WindowLink.TW * 3;
            }
        }
        return WindowLink.hex(WindowLink.digest(rgb));
    }

    public static void main(String[] args) throws Exception {
        checkDecode();
        if (args.length == 0) return;
        boolean direct = !"live".equals(args[0]);
        byte[] reference = "check".equals(args[0]) ? new byte[WindowLink.STRIDE * WindowLink.HEIGHT] : null;
        StringBuilder receipts = new StringBuilder(), decoded = new StringBuilder();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30000);
            Files.write(Paths.get("endpoint"), (server.getLocalPort() + "\n").getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE_NEW);
            Files.write(Paths.get("endpoint"), key, StandardOpenOption.APPEND);
            System.out.println("ready");
            int floor = 0;
            for (int phase = 0; phase < 3; phase++) {
                try (Socket client = server.accept()) {
                    WindowLink link = new WindowLink(client, key, floor);
                    String[][] commands = {{"focus", "type Linux", "save", "type !", "open", "zoom"},
                            {"focus", "zoom", "right", "left", "type a", "back", "open"},
                            {"focus", "open", "type  notes", "save", "open", "quit"}};
                    int extra = phase == 0 ? 48 : 0;
                    for (int i = 0; i < commands[phase].length + extra; i++) {
                        String command = i < commands[phase].length ? commands[phase][i] : "type x";
                        if (direct && i == 0) command = "focus direct";
                        long sent = System.nanoTime();
                        WindowLink.Frame f = link.request(command);
                        if (f == null) {
                            Files.write(Paths.get("received.txt"), receipts.toString().getBytes(StandardCharsets.US_ASCII),
                                    StandardOpenOption.CREATE_NEW);
                            Files.write(Paths.get("timings.txt"), decoded.toString().getBytes(StandardCharsets.US_ASCII),
                                    StandardOpenOption.CREATE_NEW);
                            System.out.println("exit_ack");
                            return;
                        }
                        if (f.gen != ++floor) throw new AssertionError("sequence");
                        if (!direct) Files.write(Paths.get("frame-" + f.gen + ".z"), f.compressed, StandardOpenOption.CREATE_NEW);
                        String image = direct ? (reference != null ? reassemble(reference, f.compressed) : "-") : f.hash;
                        String wire = direct ? f.hash : WindowLink.hex(WindowLink.digest(f.compressed));
                        String row = link.id + " " + f.seq + " " + f.gen + " " + command.split(" ")[0]
                                + " " + f.top + " " + f.rows + " " + image + " "
                                + wire + " " + sent + " " + f.received + "\n";
                        receipts.append(row);
                        decoded.append(f.gen).append(" ").append(f.decoded).append("\n");
                    }
                }
            }
            throw new AssertionError("missing quit");
        } finally {
            Files.deleteIfExists(Paths.get("endpoint"));
        }
    }
}
