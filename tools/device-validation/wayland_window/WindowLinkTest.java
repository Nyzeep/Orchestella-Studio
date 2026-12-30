// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.nyzeep.orchestella.qa.s2r04window;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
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
        WindowLink.validateTiles(1, two, WindowLink.TILE_BYTES, false);
        for (int size : new int[]{-1, 0, WindowLink.TILE_BYTES - 1, two.length}) {
            try {
                WindowLink.validateTiles(1, two, size, false);
                throw new AssertionError("stale or incomplete authenticated range");
            } catch (IOException expected) {}
        }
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

    private static String reassemble(byte[] rgb, WindowLink.Frame frame) {
        byte[] tiles = frame.payload;
        for (int pos = 0; pos < frame.payloadBytes;) {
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
        checkCommands();
        checkIdle();
        if (args.length == 0) return;
        if (!Arrays.asList("live", "direct", "check").contains(args[0])) throw new IllegalArgumentException();
        boolean direct = !"live".equals(args[0]);
        byte[] reference = "check".equals(args[0]) ? new byte[WindowLink.STRIDE * WindowLink.HEIGHT] : null;
        StringBuilder receipts = new StringBuilder(), decoded = new StringBuilder();
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        boolean created = false;
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(30000);
            Files.write(Paths.get("endpoint"), (server.getLocalPort() + "\n").getBytes(StandardCharsets.US_ASCII),
                    StandardOpenOption.CREATE_NEW);
            created = true;
            Files.write(Paths.get("endpoint"), key, StandardOpenOption.APPEND);
            System.out.print("ready\n");
            System.out.flush();
            int floor = 0;
            for (int phase = 0; phase < 3; phase++) {
                try (Socket client = server.accept()) {
                    WindowLink link = new WindowLink(client, key, floor);
                    byte[] firstBuffer = null;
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
                            System.out.print("exit_ack\n");
                            System.out.flush();
                            return;
                        }
                        if (f.gen != ++floor) throw new AssertionError("sequence");
                        if (!direct) Files.write(Paths.get("frame-" + f.gen + ".z"), f.payload, StandardOpenOption.CREATE_NEW);
                        if (direct) {
                            if (firstBuffer == null) firstBuffer = f.payload;
                            if (f.payload != firstBuffer || f.payloadBytes != f.rows * WindowLink.TILE_BYTES)
                                throw new AssertionError("tile buffer changed");
                        }
                        String image = reference != null ? reassemble(reference, f) : "-";
                        receipts.append(f.receipt(link.id, command, sent, image)).append("\n");
                        decoded.append(f.gen).append(" ").append(f.decoded).append("\n");
                    }
                }
            }
            throw new AssertionError("missing quit");
        } finally {
            if (created) Files.deleteIfExists(Paths.get("endpoint"));
        }
    }

    private static void checkIdle() throws Exception {
        WindowLink.Commands commands = new WindowLink.Commands();
        try (ServerSocketChannel server = ServerSocketChannel.open(); Selector idle = Selector.open()) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            try (Socket client = new Socket("127.0.0.1", server.socket().getLocalPort());
                 SocketChannel channel = server.accept()) {
                for (String action : new String[]{"left", "save", "cancel"}) {
                    FutureTask<String> task = new FutureTask<>(() -> commands.await(channel, idle));
                    Thread reader = new Thread(task);
                    reader.setDaemon(true);
                    reader.start();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                    while (channel.isBlocking() && System.nanoTime() < deadline) Thread.sleep(1);
                    if (channel.isBlocking()) throw new AssertionError("idle selector not registered");
                    if ("cancel".equals(action)) commands.cancel();
                    else commands.offer(action);
                    if (!action.equals(task.get(2, TimeUnit.SECONDS)) || !channel.isBlocking())
                        throw new AssertionError("idle wakeup");
                    client.getOutputStream().write(42);
                    channel.socket().setSoTimeout(2000);
                    if (channel.socket().getInputStream().read() != 42) throw new AssertionError("blocking read");
                    if (!"cancel".equals(action)) commands.confirmed();
                }
                client.shutdownOutput();
                try {
                    commands.await(channel, idle);
                    throw new AssertionError("undetected idle disconnect");
                } catch (IOException expected) {
                    if (!"idle disconnect".equals(expected.getMessage())) throw expected;
                }
                if (commands.cancel()) throw new AssertionError("invented unsent edit");
            }
        }
    }

    private static void checkCommands() throws InterruptedException {
        WindowLink.Commands commands = new WindowLink.Commands();
        for (String transition : new String[]{"mode", "reconnect", "quit"}) {
            if (!commands.offer("burst") || !"burst".equals(commands.take())
                    || !commands.offer("type 中文") || !commands.offer("save")
                    || !commands.offer(transition) || commands.offer("type late"))
                throw new AssertionError("transition admission");
            commands.confirmed();
            if (!"type 中文".equals(commands.take())) throw new AssertionError("lost edit");
            commands.confirmed();
            if (!"save".equals(commands.take())) throw new AssertionError("lost save");
            commands.confirmed();
            if (!transition.equals(commands.take()) || commands.cancel()) throw new AssertionError("transition");
            commands.begin();
        }
        commands.offer("save");
        commands.take();
        if (!commands.cancel() || !"cancel".equals(commands.take())) throw new AssertionError("missing uncertainty");
        commands.begin();
        for (int i = 0; i < 64; i++) if (!commands.offer("left")) throw new AssertionError("capacity");
        if (commands.offer("mode") || !commands.cancel()) throw new AssertionError("queue overflow");
        commands.begin();
        if (!commands.offer("right") || !"right".equals(commands.take())) throw new AssertionError("replay");
        commands.confirmed();
    }
}
