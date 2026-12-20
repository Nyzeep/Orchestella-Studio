package io.github.nyzeep.orchestella;

import static io.github.nyzeep.orchestella.TerminalFileProtocol.Reason.*;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;

import io.github.nyzeep.orchestella.TerminalFileProtocol.Failure;
import io.github.nyzeep.orchestella.TerminalFileProtocol.Reason;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class TerminalFileProtocolTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final String ACK = "prompt\r\nOE_FILE:READY\r\nOE_FILE:DIR\nOE_FILE:SETUP\nOE_FILE:NAME\n";
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();

    private TerminalFileProtocol mock(String replies) {
        return new TerminalFileProtocol(new ByteArrayInputStream(replies.getBytes(US_ASCII)), sent, () -> true);
    }

    @Test public void invalidNamesAndOversizeNeverReachGuest() {
        for (String invalid : List.of("", "../a", "a/b", "-flag", "x\ny", "x..y", "a.", "a b",
                "x;id", "a$(id)", "xx'yy", "中文", "a".repeat(61))) {
            assertEquals(NAME, assertThrows(Failure.class, () -> mock(ACK).get(invalid)).reason);
            assertEquals(NAME, assertThrows(Failure.class, () -> mock(ACK).put(invalid, new byte[0])).reason);
        }
        assertEquals(SIZE, assertThrows(Failure.class,
                () -> mock(ACK).put("x", new byte[TerminalFileProtocol.LIMIT + 1])).reason);
        assertEquals(0, sent.size());
        assertTrue(TerminalFileProtocol.validName("9" + "_".repeat(55) + ".log"));
    }

    @Test public void noFileBeforeEchoOffAndNoPublishAfterSessionChange() {
        assertThrows(Failure.class, () -> mock("login\n").put("private.bin", new byte[]{1, 2, 3}));
        String hello = sent.toString(US_ASCII);
        assertTrue(hello.contains("stty -echo"));
        assertFalse(hello.contains("OE_FILE:READY"));
        assertFalse(hello.contains("private.bin"));
        sent.reset();
        String replies = ACK + "OE_FILE:META\nOE_FILE:NEXT\nOE_FILE:VERIFIED\nOE_FILE:DONE\n";
        TerminalFileProtocol wire = new TerminalFileProtocol(new ByteArrayInputStream(replies.getBytes(US_ASCII)),
                sent, () -> !sent.toString(US_ASCII).endsWith("AQID\n"));
        assertEquals(SESSION, assertThrows(Failure.class, () -> wire.put("private.bin", new byte[]{1, 2, 3})).reason);
        assertTrue(sent.toString(US_ASCII).contains("\nprivate.bin "));
        assertTrue(sent.toString(US_ASCII).endsWith("\n3 " +
                "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81\nAQID\n"));
    }

    @Test public void untrustedRepliesAreBoundedAndMustMatchLengthDigestAndFinalAck() {
        String header = "OE_FILE:DATA 3 " + "0".repeat(64) + "\r\n";
        for (String reply : List.of("", "wrong\n", header + "bad!\n", header + "AQID\nOE_FILE:DONE\n",
                header + "AQID\n", header + "AQIDBA==\n", header + "A".repeat(1025) + "\n",
                header.replace(" 3 ", " 262145 "), header.replace(" 3 ", " -1 "), "OE_FILE:Eraw guest text\n")) {
            assertThrows(Failure.class, () -> mock(ACK + reply).get("data"));
        }
        assertThrows(Failure.class, () -> mock("\n".repeat(17000) + ACK).get("data"));
    }

    // Run the actual handshakes, fixed shell scripts and binary codec through a Linux PTY.
    // Only the /mnt prefix is redirected to a test-owned directory, never the host mount.
    private Path mount() throws IOException {
        Assume.assumeTrue(Files.isExecutable(Path.of("/usr/bin/script")) && Files.isDirectory(Path.of("/proc")));
        return Files.createDirectory(temp.getRoot().toPath().resolve("mnt"));
    }

    private OutputStream testWriter(OutputStream out, UnaryOperator<String> filter) {
        return new OutputStream() {
            @Override public void write(int b) { throw new AssertionError(); }
            @Override public void write(byte[] bytes) throws IOException {
                assertTrue("stage too large: " + bytes.length, bytes.length < 1500);
                String data = new String(bytes, US_ASCII);
                if (data.contains("/mnt")) {
                    assertTrue(data.startsWith("set -fuC"));
                    data = "base=$(pwd)\n" + data.replace("/mnt", "\"$base/mnt\"");
                }
                out.write(filter.apply(data).getBytes(US_ASCII));
                out.flush();
            }
        };
    }

    private byte[] exchange(String name, byte[] upload, UnaryOperator<String> filter) throws Exception {
        Process shell = new ProcessBuilder("/usr/bin/script", "-qefc", "exec /bin/sh -i", "/dev/null")
                .directory(temp.getRoot()).start();
        try {
            OutputStream writer = testWriter(shell.getOutputStream(), filter);
            TerminalFileProtocol protocol = new TerminalFileProtocol(shell.getInputStream(), writer, () -> true);
            if (upload == null) return protocol.get(name);
            protocol.put(name, upload);
            return null;
        } finally {
            shell.getOutputStream().close();
            if (!shell.waitFor(2, TimeUnit.SECONDS)) shell.destroyForcibly();
        }
    }

    private byte[] exchange(String name, byte[] upload) throws Exception {
        return exchange(name, upload, UnaryOperator.identity());
    }

    private void rejected(Reason expected, String name, byte[] data) {
        assertEquals(expected, assertThrows(Failure.class, () -> exchange(name, data)).reason);
    }

    @Test(timeout = 30000) public void linuxGuestMuxRoundTripAndHangupBeforePublish() throws Exception {
        Path dir = mount().resolve("exchange");
        Assume.assumeTrue(Files.isExecutable(Path.of("/usr/bin/cc")) && Files.isExecutable(Path.of("/bin/bash")));
        Path source = Path.of("guest-assets/agent/terminal-pty.c");
        if (!Files.exists(source)) source = Path.of("..").resolve(source);
        Assume.assumeTrue(Files.isRegularFile(source));
        Path binary = temp.getRoot().toPath().resolve("pty-test");
        assertEquals(0, new ProcessBuilder("/usr/bin/cc", "-DPTY_TEST", source.toString(), "-o",
                binary.toString(), "-lutil").inheritIO().start().waitFor());
        ProcessBuilder builder = new ProcessBuilder(binary.toString()).directory(temp.getRoot());
        builder.environment().clear();
        builder.environment().put("PATH", "/usr/bin:/bin");
        builder.environment().put("HOME", temp.getRoot().toString());
        Process server = builder.start();
        try (TerminalPtyHub hub = new TerminalPtyHub(server.getInputStream(), server.getOutputStream(),
                server.getOutputStream())) {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!hub.available() && System.nanoTime() < until) Thread.sleep(5);
            assertTrue(hub.available());
            byte[] data = new byte[4097];
            new Random(7).nextBytes(data);
            for (int i = 0; i < 3; i++) {
                ExecutionSession child = hub.open(132, 32);
                try {
                    OutputStream out = testWriter(child.terminalInput(), row -> {
                        if (row.equals("PUBLISH\n") && Files.exists(dir.resolve("saved"))) {
                            throw new IllegalStateException("simulated disconnect");
                        }
                        return row;
                    });
                    var protocol = new TerminalFileProtocol(child.terminalOutput(), out, () -> true);
                    if (i == 0) protocol.put("saved", data);
                    if (i == 1) assertArrayEquals(data, protocol.get("saved"));
                    if (i == 2) assertThrows(IllegalStateException.class, () -> protocol.put("cancelled", data));
                } finally {
                    child.close();
                }
            }
            until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (dir.toFile().list().length != 1 && System.nanoTime() < until) Thread.sleep(5);
            assertArrayEquals(new String[]{"saved"}, dir.toFile().list());
            assertTrue(hub.available());
        } finally {
            if (!server.waitFor(2, TimeUnit.SECONDS)) server.destroyForcibly();
        }
    }

    @Test(timeout = 30000) public void linuxShellRoundTripsBinaryAndEmptyFilesWithoutExecutionOrOverwrite() throws Exception {
        Path dir = mount().resolve("exchange");
        for (int size : new int[]{0, 1, 768, 769, TerminalFileProtocol.LIMIT}) {
            byte[] data = new byte[size];
            new Random(size).nextBytes(data);
            String name = "file_" + size + ".bin";
            exchange(name, data);
            assertArrayEquals(data, Files.readAllBytes(dir.resolve(name)));
            assertArrayEquals(data, exchange(name, null));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(name))));
        }
        byte[] script = "#!/bin/sh\ntouch executed\n".getBytes(US_ASCII);
        exchange("script.sh", script);
        rejected(EXISTS, "script.sh", new byte[0]);
        assertFalse(Files.exists(dir.resolve("executed")));
        assertArrayEquals(script, Files.readAllBytes(dir.resolve("script.sh")));
        assertEquals(6, dir.toFile().list().length);
    }

    @Test(timeout = 15000) public void linuxShellRefusesDirectoryRedirectionAndSharedWriteAccess() throws Exception {
        Path mnt = mount();
        Path target = Files.createDirectory(mnt.resolveSibling("outside"));
        Path exchange = Files.createSymbolicLink(mnt.resolve("exchange"), target);
        rejected(DIRECTORY, "x", new byte[0]);
        rejected(DIRECTORY, "x", null);
        Files.delete(exchange);
        Files.createDirectory(exchange);
        Files.setPosixFilePermissions(exchange, PosixFilePermissions.fromString("rwxrwxrwx"));
        rejected(DIRECTORY, "x", new byte[0]);
        Files.delete(exchange);
        Files.delete(mnt);
        Files.createSymbolicLink(mnt, target);
        rejected(DIRECTORY, "x", new byte[0]);
        assertEquals(0, target.toFile().list().length);
    }

    @Test(timeout = 20000) public void linuxShellRejectsLinksFifoDirectoriesAndOversize() throws Exception {
        Path dir = Files.createDirectory(mount().resolve("exchange"));
        Path outside = Files.write(dir.resolveSibling("outside"), new byte[]{1});
        Files.createLink(dir.resolve("hard"), outside);
        Files.createSymbolicLink(dir.resolve("soft"), outside);
        Files.createSymbolicLink(dir.resolve("dangling"), dir.resolve("missing"));
        Files.createDirectory(dir.resolve("folder"));
        assertEquals(0, new ProcessBuilder("mkfifo", dir.resolve("pipe").toString()).start().waitFor());
        for (String name : List.of("hard", "soft", "dangling", "folder", "pipe")) {
            rejected(UNSAFE, name, null);
            rejected(EXISTS, name, new byte[0]);
        }
        rejected(MISSING, "missing", null);
        Files.write(dir.resolve("large"), new byte[TerminalFileProtocol.LIMIT + 1]);
        rejected(SIZE, "large", null);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(outside));
        assertEquals(6, dir.toFile().list().length);
    }

    @Test(timeout = 10000) public void linuxShellRejectsSameLengthOverwriteDuringDownload() throws Exception {
        Path dir = Files.createDirectory(mount().resolve("exchange"));
        Path file = Files.write(dir.resolve("sample"), new byte[]{1, 2, 3});
        assertEquals(VERIFY, assertThrows(Failure.class, () -> exchange("sample", null, row -> {
            if (row.equals("NEXT\n")) {
                try { Files.write(file, new byte[]{4, 5, 6}); }
                catch (IOException e) { throw new AssertionError(e); }
            }
            return row;
        })).reason);
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(file));
        assertEquals(1, dir.toFile().list().length);
    }

    @Test(timeout = 10000) public void linuxShellChecksIntegrityAndConflictsAgainBeforePublication() throws Exception {
        Path dir = mount().resolve("exchange");
        Path file = dir.resolve("test");
        byte[] data = {1, 2, 3};
        assertEquals(VERIFY, assertThrows(Failure.class, () ->
                exchange("test", data, row -> row.replaceFirst("^test ", "est "))).reason);
        assertFalse(Files.exists(dir.resolve("est")));
        assertEquals(VERIFY, assertThrows(Failure.class,
                () -> exchange("test", data, row -> row.equals("AQID\n") ? "AQIA\n" : row)).reason);
        assertFalse(Files.exists(file));
        assertEquals(EXISTS, assertThrows(Failure.class, () -> exchange("test", data, row -> {
            if (row.equals("PUBLISH\n")) {
                try { Files.createFile(file); } catch (IOException e) { throw new AssertionError(e); }
            }
            return row;
        })).reason);
        assertEquals(0, Files.size(file));
        assertEquals(1, dir.toFile().list().length);
    }
}
