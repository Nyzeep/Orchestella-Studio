package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TerminalArtifactProtocolTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void onlyRelativePathsWithinProjectComponentRulesReachTheShell() throws Exception {
        for (String path : List.of("", ".", "../x", "x/..", "a/.gitignore", ".editorconfig", "x/.secret",
                "/a", "a/", "a//b", "a..b", "a.", "a\\b", "a\nid", "a;id", "a$(id)", "a b",
                "a/b/c/d/e/f/g/h", "a/" + "界".repeat(86), "x".repeat(256))) {
            ByteArrayOutputStream written = new ByteArrayOutputStream();
            var wire = new TerminalArtifactProtocol(InputStream.nullInputStream(), written, () -> true, false, null);
            assertThrows(IOException.class, () -> wire.open(path));
            assertEquals(0, written.size());
        }
        TerminalArtifactProtocol.checkPath(String.join("/", java.util.Collections.nCopies(7, "界".repeat(85))));
        InputStream in = InputStream.nullInputStream();
        OutputStream out = OutputStream.nullOutputStream();
        for (String user : List.of("", "root", "nobody", "xx\n", "ab;id", "-a", "u".repeat(17))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new TerminalArtifactProtocol(in, out, () -> true, true, user));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new TerminalArtifactProtocol(in, out, () -> true, false, "dev"));
        assertEquals(1L << 30, TerminalArtifactProtocol.LIMIT);
    }

    @Test public void loaderHonoursUmlCreditsAndNeverFallsBackToShell() {
        for (String wrong : List.of("SHELL", "READY", "PART 0", "PART 4096", "bad detail")) {
            byte[] reply = ("OE_ARTIFACT:BOOT\nOE_ARTIFACT:" + wrong + "\n").getBytes(US_ASCII);
            ByteArrayOutputStream sent = new ByteArrayOutputStream();
            var wire = new TerminalArtifactProtocol(new ByteArrayInputStream(reply), sent, () -> true, true, "labdev");
            IOException rejected = assertThrows(IOException.class, () -> wire.open("private-name"));
            assertFalse(rejected.getMessage().contains("detail"));
            String handshake = sent.toString(US_ASCII);
            assertFalse(handshake.contains("private-name"));
            assertFalse(handshake.contains("labdev"));
            assertFalse(handshake.contains("OE_ARTIFACT:BOOT"));
            assertEquals(2048, handshake.length() - handshake.indexOf('\r') - 1);
        }
    }

    // A scripted, one-credit-at-a-time peer. Reading ahead or skipping a boundary fails.
    private static final class Wire extends OutputStream {
        final byte[] body = new byte[TerminalArtifactProtocol.WINDOW + 3];
        final String error;
        boolean live = true;
        String tag;
        int sends;
        ByteArrayInputStream reply = new ByteArrayInputStream(new byte[0]);
        final TerminalArtifactProtocol protocol = new TerminalArtifactProtocol(new InputStream() {
            @Override public int read() { return reply.read(); }
            @Override public int read(byte[] b, int off, int len) { return reply.read(b, off, len); }
        }, this, () -> live, false, null);

        Wire(String error) {
            this.error = error;
            new Random(998).nextBytes(body);
        }

        @Override public void write(int b) { fail("unexpected one-byte send"); }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            assertEquals(0, reply.available());
            String request = new String(bytes, offset, length, UTF_8);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            switch (++sends) {
                case 1 -> out.write("prompt\r\nOE_ARTIFACT:BOOT\n".getBytes(US_ASCII));
                case 2 -> out.write("OE_ARTIFACT:READY\n".getBytes(US_ASCII));
                case 3 -> {
                    assertTrue(request.endsWith(" - 目录/结果.bin\n"));
                    tag = "OE_ARTIFACT:" + request.substring(0, 64);
                    String size = switch (error) {
                        case "negative" -> "-1";
                        case "oversize" -> "1073741825";
                        case "overflow" -> "9".repeat(22);
                        default -> String.valueOf(body.length);
                    };
                    out.write(((error.equals("tag") ? "old" : tag) + " SIZE " + size + "\n").getBytes(US_ASCII));
                }
                case 4, 5 -> {
                    int start = (sends - 4) * TerminalArtifactProtocol.WINDOW;
                    int count = Math.min(body.length - start, TerminalArtifactProtocol.WINDOW);
                    assertEquals("NEXT " + start + "\n", request);
                    out.write((tag + " DATA " + (error.equals("offset") ? 1 : start) + "\n").getBytes(US_ASCII));
                    out.write(body, start, error.equals("short") ? 1 : count);
                }
                case 6 -> {
                    assertEquals("CHECK " + body.length + "\n", request);
                    try {
                        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
                        out.write((tag + " DONE " + body.length + " " +
                                (error.equals("hash") ? "0".repeat(64) : hash) + "\n").getBytes(US_ASCII));
                    } catch (java.security.NoSuchAlgorithmException impossible) {
                        throw new AssertionError(impossible);
                    }
                }
                default -> fail("unexpected credit");
            }
            reply = new ByteArrayInputStream(out.toByteArray());
        }

        TerminalArtifactProtocol.Source open() throws IOException { return protocol.open("目录/结果.bin"); }
    }

    @Test public void oneWindowAndExplicitVerifiedEof() throws Exception {
        Wire wire = new Wire("");
        try (var source = wire.open()) {
            assertEquals(wire.body.length, source.size());
            assertEquals(3, wire.sends);
            assertThrows(IOException.class, wire::open);
            assertEquals(wire.body[0] & 255, source.read());
            assertEquals(4, wire.sends);
            assertArrayEquals(Arrays.copyOfRange(wire.body, 1, wire.body.length),
                    source.readNBytes(wire.body.length - 1));
            assertEquals(5, wire.sends);
            assertEquals(0, source.read(new byte[0]));
            assertEquals(5, wire.sends);
            assertEquals(-1, source.read());
            assertEquals(-1, source.read());
            assertEquals(6, wire.sends);
        }
    }

    @Test public void rejectsStaleRepliesBadFramesTruncationAndDamagedChecksum() throws Exception {
        for (String failure : List.of("negative", "oversize", "overflow", "tag")) {
            assertThrows(IOException.class, new Wire(failure)::open);
        }
        for (String failure : List.of("offset", "short", "hash")) {
            Wire wire = new Wire(failure);
            try (var source = wire.open()) {
                if (failure.equals("hash")) {
                    assertArrayEquals(wire.body, source.readNBytes(wire.body.length));
                    assertThrows(IOException.class, source::read);
                } else {
                    assertThrows(IOException.class, source::readAllBytes);
                }
                int sends = wire.sends;
                assertThrows(IOException.class, source::read);
                assertEquals(sends, wire.sends);
            }
        }
    }

    @Test public void cancellationFailureAndEarlyCloseAreTerminal() throws Exception {
        Wire wire = new Wire("");
        var stream = wire.open();
        assertTrue(stream.read() >= 0);
        wire.live = false;
        assertThrows(InterruptedIOException.class, stream::read);
        wire.live = true;
        assertThrows(IOException.class, stream::read);
        assertEquals(4, wire.sends);
        Wire early = new Wire("");
        var abandoned = early.open();
        abandoned.close();
        assertThrows(IOException.class, abandoned::read);
        assertEquals(3, early.sends);
        Wire stopped = new Wire("");
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class, stopped::open);
        } finally {
            assertTrue(Thread.interrupted());
        }
        assertEquals(0, stopped.sends);
    }

    private static Path directory(Path path) throws IOException {
        return Files.createDirectories(path,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    // Real PTY and Python helper. Redirect only the fixed mount argument to a test directory.
    private final class Linux implements AutoCloseable {
        final Path mount;
        final Path base;
        final Process process;

        Linux() throws Exception {
            Assume.assumeTrue(Files.isExecutable(Path.of("/usr/bin/script"))
                    && Files.isExecutable(Path.of("/usr/bin/python3"))
                    && Files.isDirectory(Path.of("/proc/self/fd")));
            Path root = temp.newFolder().toPath();
            mount = directory(root.resolve("mnt"));
            base = directory(mount.resolve("exchange"));
            ProcessBuilder builder = new ProcessBuilder("/usr/bin/script", "-qefc", "/bin/sh", "/dev/null")
                    .directory(root.toFile());
            builder.environment().put("HOME", root.toString());
            builder.environment().put("SHELL", "/bin/sh");
            process = builder.start();
        }

        TerminalArtifactProtocol.Source open(String path, boolean uml, String account) throws IOException {
            var command = new FilterOutputStream(process.getOutputStream()) {
                boolean first = true;
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    if (first) {
                        first = false;
                        String prepare = new String(b, off, len, US_ASCII);
                        assertTrue(prepare.endsWith("\r"));
                        assertTrue(prepare.contains(" /mnt "));
                        out.write(prepare.replace(" /mnt ", " ./mnt ").getBytes(US_ASCII));
                    } else {
                        assertTrue(!uml || len <= 2048);
                        out.write(b, off, len);
                    }
                }
            };
            return new TerminalArtifactProtocol(process.getInputStream(), command, () -> true, uml, account).open(path);
        }

        @Override public void close() throws Exception {
            process.getOutputStream().close();
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
        }
    }

    @Test(timeout = 30000) public void linuxBinaryAndZeroLengthWithRealPty() throws Exception {
        byte[] large = new byte[ProjectRules.TOTAL + 3];
        new Random(421).nextBytes(large);
        for (byte[] data : List.of(large, new byte[0])) {
            try (Linux guest = new Linux()) {
                Path folder = directory(guest.base.resolve("项目"));
                Files.write(folder.resolve("归档.bin"), data);
                try (var stream = guest.open("项目/归档.bin", data.length > 0, null)) {
                    assertEquals(data.length, stream.size());
                    assertArrayEquals(data, stream.readAllBytes());
                    assertEquals(-1, stream.read());
                }
                assertEquals(1, folder.toFile().list().length);
            }
        }
    }

    // Opt in to a full GiB on the real PTY. The input is sparse and the heap can be smaller than 64 MiB.
    @Test(timeout = 180000) public void linuxReadsExactLimitAtMaximumDepthAndUtf8Width() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("orchestella.test.artifactLimit"));
        try (Linux guest = new Linux()) {
            String part = "界".repeat(85);
            String path = String.join("/", java.util.Collections.nCopies(7, part));
            Path input = guest.base.resolve(path);
            directory(input.getParent());
            try (RandomAccessFile file = new RandomAccessFile(input.toFile(), "rw")) {
                file.seek(TerminalArtifactProtocol.LIMIT - 1);
                file.write(0xA5);
            }
            try (var stream = guest.open(path, true, null)) {
                assertEquals(TerminalArtifactProtocol.LIMIT, stream.size());
                byte[] buffer = new byte[65536];
                long total = 0;
                int last = -1;
                for (int n; (n = stream.read(buffer)) != -1; ) {
                    total += n;
                    last = buffer[n - 1] & 255;
                }
                assertEquals(TerminalArtifactProtocol.LIMIT, total);
                assertEquals(0xA5, last);
            }
        }
    }

    @Test(timeout = 20000) public void linuxRefusesReplacedDirectoryOrFileAndConcurrentMutation() throws Exception {
        for (String scenario : List.of("directory", "replace", "edit", "append", "link")) {
            try (Linux guest = new Linux()) {
                Path folder = directory(guest.base.resolve("demo"));
                Path file = Files.write(folder.resolve("data"), "abc".getBytes(US_ASCII));
                try (var stream = guest.open("demo/data", false, null)) {
                    assertArrayEquals("abc".getBytes(US_ASCII), stream.readNBytes(3));
                    switch (scenario) {
                        case "directory" -> {
                            Files.move(folder, guest.base.resolve("prior"));
                            directory(folder);
                            Files.write(file, "abc".getBytes(US_ASCII));
                        }
                        case "replace" -> Files.move(file, folder.resolve("prior"));
                        case "edit" -> Files.write(file, "xyz".getBytes(US_ASCII));
                        case "append" -> Files.write(file, "abc-more".getBytes(US_ASCII));
                        case "link" -> Files.createLink(folder.resolve("more"), file);
                    }
                    assertThrows(IOException.class, stream::read);
                }
            }
        }
    }

    @Test(timeout = 20000) public void linuxRejectsLinksPipeMissingPrivateUserAndOversizeBeforeSendingData() throws Exception {
        for (String scenario : List.of("symlink", "parent", "hardlink", "fifo", "directory", "private", "oversize")) {
            try (Linux guest = new Linux()) {
                Path file = guest.base.resolve("input");
                Path other = Files.write(guest.mount.resolve("other"), "abc".getBytes(US_ASCII));
                switch (scenario) {
                    case "symlink" -> Files.createSymbolicLink(file, other);
                    case "parent" -> Files.createSymbolicLink(file, guest.mount);
                    case "hardlink" -> Files.createLink(file, other);
                    case "fifo" -> assertEquals(0, new ProcessBuilder("mkfifo", file.toString()).start().waitFor());
                    case "directory" -> Files.createDirectory(file);
                    case "private" -> Files.write(file, "never fall back to exchange".getBytes(US_ASCII));
                    case "oversize" -> {
                        try (RandomAccessFile sparse = new RandomAccessFile(file.toFile(), "rw")) {
                            sparse.setLength(TerminalArtifactProtocol.LIMIT + 1);
                        }
                    }
                }
                String name = scenario.equals("parent") ? "input/other" : "input";
                String account = scenario.equals("private") ? "oe-no-such-user" : null;
                assertThrows(IOException.class, () -> guest.open(name, true, account));
            }
        }
    }
}
