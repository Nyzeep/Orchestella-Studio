// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r03window;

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

    public static void main(String[] args) throws Exception {
        checkDecode();
        if (args.length == 0) return;
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(15000);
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
                        long sent = System.nanoTime();
                        WindowLink.Frame f = link.request(command);
                        if (f == null) {
                            System.out.println("exit_ack");
                            return;
                        }
                        if (f.gen != ++floor) throw new AssertionError("sequence");
                        Files.write(Paths.get("frame-" + f.gen + ".z"), f.compressed, StandardOpenOption.CREATE_NEW);
                        String row = link.id + " " + f.seq + " " + f.gen + " " + command.split(" ")[0]
                                + " " + f.top + " " + f.rows + " " + f.hash + " "
                                + WindowLink.hex(WindowLink.digest(f.compressed)) + " " + sent + " " + f.received + "\n";
                        Files.write(Paths.get("received.txt"), row.getBytes(StandardCharsets.US_ASCII),
                                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    }
                }
            }
            throw new AssertionError("missing quit");
        } finally {
            Files.deleteIfExists(Paths.get("endpoint"));
        }
    }
}
