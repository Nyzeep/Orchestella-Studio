package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public class TerminalProjectProtocolTest {
    @Parameterized.Parameters(name = "withoutPython={0}")
    public static Object[] modes() { return new Object[]{false, true}; }
    @Parameterized.Parameter public boolean withoutPython;
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();

    private TerminalProjectProtocol mock(String replies) {
        return new TerminalProjectProtocol(new ByteArrayInputStream(replies.getBytes(ISO_8859_1)), sent, () -> true);
    }

    @Test public void rejectsInvalidInputsBeforeHandshakeAndKeepsDataOutOfShell() {
        for (String name : List.of(".", ".gitignore", "../work", "test/x", "x..y", "ab.", "-f", "a\nid")) {
            assertThrows(IOException.class, () -> mock("").snapshot(name));
            assertThrows(IOException.class, () -> mock("").publish(name, Map.of()));
        }
        for (String path : List.of("a/b", ".env", ".ssh", ".git", "a;id", "x\\b", "a\rb", "x".repeat(256))) {
            assertThrows(IOException.class, () -> mock("").publish("work", Map.of(path, new byte[0])));
        }
        assertThrows(IOException.class, () -> mock("").publish("work", Map.of("A", new byte[0], "a", new byte[0])));
        assertThrows(IOException.class, () -> mock("").publish("work", Map.of("a", new byte[ProjectRules.EACH + 1])));
        assertEquals(0, sent.size());
        IOException failure = assertThrows(IOException.class, () ->
                mock("prompt\nOE_PROJECT:ETOOLS\r\n").publish("private", Map.of("file", new byte[0])));
        assertTrue(failure.getMessage().contains("python3"));
        String login = sent.toString(US_ASCII);
        assertTrue(login.contains("stty -echo"));
        assertFalse(login.contains("OE_PROJECT:BOOT"));
        assertFalse(login.contains("private"));
    }

    private static String running() {
        return "OE_PROJECT:BOOT\nOE_PROJECT:READY\n";
    }

    private String umlHelper() {
        String program = withoutPython ? TerminalProjectShell.PROGRAM.trim() : TerminalProjectGuest.PROGRAM;
        return Base64.getEncoder().encodeToString(program.replace("%UPLOAD%", "2048").getBytes(US_ASCII));
    }

    private String umlBoot() {
        return withoutPython ? "OE_PROJECT:SHELL\nOE_PROJECT:LOAD\n" : "OE_PROJECT:BOOT\n";
    }

    @Test public void umlRejectsEarlyOrOutOfSequenceLoaderCredits() {
        assertEquals(2048, TerminalProjectProtocol.UML_WINDOW);
        String helper = umlHelper();
        for (String bad : List.of("READY", "PART 0", "PART 4096", "NEXT 0")) {
            sent.reset();
            String ack = umlBoot() + "OE_PROJECT:" + bad + "\n";
            var wire = new TerminalProjectProtocol(new ByteArrayInputStream(ack.getBytes(US_ASCII)), sent,
                    () -> true, true);
            assertThrows(IOException.class, () -> wire.publish("demo", Map.of()));
            String writes = sent.toString(US_ASCII);
            assertTrue(writes.endsWith(helper.substring(0, 2048)));
            assertFalse(writes.contains("PUT demo "));
        }
    }

    @Test public void privateProjectsCannotUseShellFallbackOrAnUntrustedAccount() {
        for (String user : List.of("root", "nobody", "", "../user", "user\n", "user'")) {
            assertThrows(IllegalArgumentException.class, () -> TerminalProjectGuest.program(user));
        }
        assertThrows(IllegalArgumentException.class, () -> new TerminalProjectProtocol(
                new ByteArrayInputStream(new byte[0]), sent, () -> true, false, "editor"));
        var protocol = new TerminalProjectProtocol(new ByteArrayInputStream("OE_PROJECT:SHELL\n".getBytes(US_ASCII)),
                sent, () -> true, true, "editor");
        assertThrows(ProjectProblem.class, () -> protocol.publish("demo", Map.of()));
        assertFalse(sent.toString(US_ASCII).contains("PUT demo"));
    }

    @Test(timeout = 5000) public void umlSilentLoaderAndMissingFirstCreditCloseOnlyTheBlockedChannel() throws Exception {
        for (boolean ready : List.of(false, true)) {
            sent.reset();
            StringBuilder replies = new StringBuilder(umlBoot());
            String helper = umlHelper();
            if (ready) {
                for (int pos = 2048; pos < helper.length(); pos += 2048) {
                    replies.append("OE_PROJECT:PART ").append(pos).append('\n');
                }
                replies.append("OE_PROJECT:READY\n");
            }
            try (PipedInputStream input = new PipedInputStream();
                 PipedOutputStream peer = new PipedOutputStream(input)) {
                peer.write(replies.toString().getBytes(US_ASCII));
                var wire = new TerminalProjectProtocol(input, sent, () -> true, true);
                try (var guard = wire.watchStall(150, () -> {
                    try { peer.close(); } catch (IOException ignored) { }
                })) {
                    assertThrows(IOException.class, () -> wire.publish("demo", Map.of("a", new byte[2048])));
                }
                assertTrue(wire.timedOut());
                String writes = sent.toString(US_ASCII);
                if (ready) {
                    int request = writes.indexOf("PUT demo ");
                    assertTrue(request > 0);
                    assertTrue(writes.substring(0, request).endsWith(helper));
                    assertEquals(writes.length() - 1, writes.indexOf('\n', request));
                } else {
                    assertTrue(writes.endsWith(helper.substring(0, 2048)));
                }
                assertFalse(writes.contains("PUBLISH\n"));
            }
        }
    }

    @Test public void loginCommandMarkerCanExceedControlLineWidthOnlyBeforeHandshake() throws Exception {
        // Match the OSC emitted by guest-assets/shell/20-orchestella-terminal-integration.sh.
        assertThrows(IOException.class, () -> mock("").snapshot("demo"));
        String command = sent.toString(US_ASCII).stripTrailing();
        String marker = "\033]133;C;cmd=" + Base64.getEncoder().encodeToString(command.getBytes(US_ASCII))
                + "\007\r\n";
        sent.reset();
        String boot = "OE_PROJECT:" + (withoutPython ? "SHELL" : "BOOT") + "\r\n";
        String ready = (withoutPython ? "OE_PROJECT:LOAD\r\n" : "") + "OE_PROJECT:READY\r\n";
        if (withoutPython) ready += "OE_PROJECT:ROOTS 6\ndemo\0/";
        final String handshake = ready;
        String empty = "OE_PROJECT:DATA 0 " + ProjectRules.INSTANCE.digest(Map.of()) + "\r\nOE_PROJECT:DONE\r\n";
        assertTrue(mock(marker + boot + ready + empty).snapshot("demo").isEmpty());
        assertThrows(IOException.class, () -> mock(marker.repeat(20) + boot + handshake + empty).snapshot("demo"));
        assertThrows(IOException.class, () -> mock(boot + marker + handshake + empty).snapshot("demo"));
    }

    @Test public void malformedRepliesCannotProduceASnapshotOrPublishReceipt() throws Exception {
        String empty = ProjectRules.INSTANCE.digest(Map.of());
        for (String response : List.of("OE_PROJECT:DATA 0 " + empty + "\n", "OE_PROJECT:DATA 9999999 " + empty + "\n",
                "OE_PROJECT:DATA 3 " + empty + "\nAQID\nOE_PROJECT:DONE\n",
                "OE_PROJECT:DATA 1 " + empty + "\n#\n", "OE_PROJECT:Eprivate trace\n", "a".repeat(1026))) {
            IOException error = assertThrows(IOException.class, () -> mock(running() + response).snapshot("demo"));
            assertFalse(error.getMessage().contains("private"));
        }
        byte[] duplicate = ByteBuffer.allocate(18).putInt(1).putInt(-1).put((byte) 'a')
                .putInt(1).putInt(0).put((byte) 'a').array();
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(duplicate));
        String reply = "OE_PROJECT:DATA 18 " + hash + "\n" + new String(duplicate, ISO_8859_1)
                + "OE_PROJECT:DONE\n";
        assertThrows(IOException.class, () -> mock(running() + reply).snapshot("demo"));
        assertThrows(IOException.class, () -> mock("\n".repeat(17000) + running()).snapshot("demo"));
        assertThrows(IOException.class, () ->
                mock(running() + "OE_PROJECT:VERIFIED " + empty + "\n").publish("demo", Map.of()));
        assertTrue(sent.toString(US_ASCII).endsWith("PUBLISH\n"));
    }

    // Exercise the actual guest mux, forkpty, shell login and both isolated helpers.
    // The fixed mount argument must be redirected before a command is allowed through.
    private interface Edit { String apply(String row) throws IOException; }

    private final class Guest implements AutoCloseable {
        final boolean uml;
        final Path root = temp.getRoot().toPath();
        final Path mount = Files.createDirectory(root.resolve("mnt"));
        final Path base = mount.resolve("exchange");
        final Process server;
        final TerminalPtyHub hub;

        Guest() throws Exception {
            this(false);
        }

        Guest(boolean uml) throws Exception {
            this.uml = uml;
            Assume.assumeTrue(Files.isExecutable(Path.of("/usr/bin/cc")) &&
                    (withoutPython || Files.isExecutable(Path.of("/usr/bin/python3"))) &&
                    Files.isExecutable(Path.of("/bin/bash")));
            Path source = Path.of("guest-assets/agent/terminal-pty.c");
            if (!Files.exists(source)) source = Path.of("..").resolve(source);
            Assume.assumeTrue(Files.isRegularFile(source));
            Files.setPosixFilePermissions(mount, PosixFilePermissions.fromString("rwx------"));
            Path binary = root.resolve("pty-test");
            assertEquals(0, new ProcessBuilder("/usr/bin/cc", "-DPTY_TEST", source.toString(), "-o",
                    binary.toString(), "-lutil").inheritIO().start().waitFor());
            ProcessBuilder builder = new ProcessBuilder(binary.toString()).directory(root.toFile());
            builder.environment().clear();
            builder.environment().put("PATH", "/usr/bin:/bin");
            builder.environment().put("SHELL", "/bin/sh");
            builder.environment().put("HOME", root.toString());
            server = builder.start();
            hub = new TerminalPtyHub(server.getInputStream(), server.getOutputStream(), server.getOutputStream());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!hub.available() && System.nanoTime() < until) Thread.sleep(5);
            assertTrue(hub.available());
        }

        Map<String, byte[]> exchange(String name, Map<String, byte[]> upload, Edit edit, BooleanSupplier current)
                throws Exception {
            ExecutionSession child = hub.openTransfer(132, 32);
            try {
                // Simulate the outer UML serial line, which is absent from
                // the Linux forkpty fixture. Even the loader must wait for ACKs.
                int[] pending = {0};
                var input = new FilterInputStream(child.terminalOutput()) {
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        int count = super.read(bytes, offset, length);
                        if (count > 0) pending[0] = 0;
                        return count;
                    }
                };
                OutputStream out = new OutputStream() {
                    boolean first = true;
                    @Override public void write(int b) { throw new AssertionError(); }
                    @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                        pending[0] += length;
                        int limit = uml ? TerminalProjectProtocol.UML_WINDOW : TerminalProjectProtocol.WINDOW;
                        assertTrue("unpaced stage: " + pending[0], pending[0] <= limit);
                        String row = new String(bytes, offset, length, ISO_8859_1);
                        if (first) {
                            assertTrue(row.contains("\"$1\" /mnt "));
                            assertTrue(row.contains("-s -- /mnt "));
                            row = row.replace(" /mnt ", " ./mnt ");
                            if (withoutPython) row = row.replace("/usr/bin/python3", "/no-python-for-test");
                            first = false;
                        }
                        child.terminalInput().write(edit.apply(row).getBytes(ISO_8859_1));
                    }
                };
                var protocol = new TerminalProjectProtocol(input, out, current, uml);
                if (upload == null) return protocol.snapshot(name);
                protocol.publish(name, upload);
                return null;
            } finally {
                child.close();
            }
        }

        void put(String name, Map<String, byte[]> files) throws Exception {
            exchange(name, files, row -> row, () -> true);
        }

        Map<String, byte[]> get(String name) throws Exception {
            return exchange(name, null, row -> row, () -> true);
        }

        void awaitCleanup() throws Exception {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (var paths = Files.list(base)) {
                    if (paths.noneMatch(path -> path.getFileName().toString().startsWith(".oe-project"))) return;
                }
                if (System.nanoTime() >= until) fail("staging directory left behind");
                Thread.sleep(5);
            }
        }

        @Override public void close() throws Exception {
            hub.close();
            if (!server.waitFor(2, TimeUnit.SECONDS)) server.destroyForcibly();
        }
    }

    @Test(timeout = 30000) public void linuxKeepsUtf8BytesAcrossPublishEditAndReopen() throws Exception {
        try (Guest guest = new Guest(true)) {
            var files = new LinkedHashMap<String, byte[]>();
            files.put("资料", null);
            files.put("资料/笔记.md", "手机".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            files.put("𠀀", new byte[0]);
            files.put("각", new byte[]{3, 2, 1});
            files.put("Ａ", new byte[]{1});
            files.put("词".repeat(85), null);
            files.put("e\u0301", null);
            guest.put("中文项目", files);
            assertEquals(ProjectRules.INSTANCE.digest(files), ProjectRules.INSTANCE.digest(guest.get("中文项目")));
            Path root = guest.base.resolve("中文项目");
            Files.write(root.resolve("资料/笔记.md"), "来宾修改".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertArrayEquals(Files.readAllBytes(root.resolve("资料/笔记.md")), guest.get("中文项目").get("资料/笔记.md"));
            Files.createDirectory(root.resolve("É"));
            assertThrows(IOException.class, () -> guest.get("中文项目"));
        }
    }

    @Test(timeout = 30000) public void linuxRefusesCanonicalAliasesOfTheProjectRoot() throws Exception {
        try (Guest guest = new Guest()) {
            guest.put("é", Map.of("文件", new byte[]{1}));
            assertThrows(IOException.class, () -> guest.put("e\u0301", Map.of()));
            Files.createDirectory(guest.base.resolve("e\u0301"));
            assertThrows(IOException.class, () -> guest.get("é"));
            assertThrows(IOException.class, () -> guest.get("e\u0301"));
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(guest.base.resolve("é/文件")));
        }
    }

    @Test(timeout = 30000) public void linuxRunsActualTextLabOnlyOnExplicitRequest() throws Exception {
        try (Guest guest = new Guest()) {
            ProjectTemplate sample = ProjectTemplates.INSTANCE.available(false).stream()
                    .filter(t -> t.getName().equals("text-lab")).findFirst().orElseThrow();
            boolean[] shell = {false};
            guest.exchange("text-lab", sample.getFiles(), row -> {
                if (row.startsWith("load() {")) shell[0] = true;
                return row;
            }, () -> true);
            assertEquals(withoutPython, shell[0]);
            Path dir = guest.base.resolve("text-lab");
            assertFalse(Files.exists(dir.resolve("result.txt")));
            Process run = new ProcessBuilder("/bin/sh", "run.sh").directory(dir.toFile()).start();
            assertEquals(0, run.waitFor());
            Map<String, byte[]> back = guest.get("text-lab");
            assertEquals(Integer.toString(sample.getFiles().get("data/input.txt").length),
                    new String(back.get("result.txt"), US_ASCII).trim());
            assertNull(back.get("data"));
            assertEquals(sample.getFiles().size() + 1, back.size());
            sample.getFiles().forEach((path, data) -> assertArrayEquals(data, back.get(path)));
        }
    }

    @Test(timeout = 20000) public void linuxUnusableInterpreterFallsBackBeforeAnyProjectRequest() throws Exception {
        try (Guest guest = new Guest()) {
            boolean[] booted = {false};
            Edit broken = row -> {
                if (row.startsWith("exec /bin/sh")) {
                    // Exists and is executable, but cannot run the required standard library.
                    return row.replace("/usr/bin/python3", "/bin/false").replace("/no-python-for-test", "/bin/false");
                }
                if (row.startsWith("load() {")) booted[0] = true;
                if (row.startsWith("PUT ") || row.startsWith("GET ")) assertTrue(booted[0]);
                return row;
            };
            Map<String, byte[]> sample = new LinkedHashMap<>();
            sample.put("src", null);
            sample.put("src/note.txt", "hi".getBytes(US_ASCII));
            sample.put("empty", null);
            sample.put("zero", new byte[0]);
            guest.exchange("project", sample, broken, () -> true);
            booted[0] = false;
            Map<String, byte[]> files = guest.exchange("project", null, broken, () -> true);
            assertEquals(sample.keySet(), files.keySet());
            sample.forEach((key, bytes) -> assertArrayEquals(bytes, files.get(key)));
        }
    }

    @Test(timeout = 20000) public void linuxOneOfTwoPrivatePtysWinsAndNestedLinkSwapCannotEscape() throws Exception {
        try (Guest guest = new Guest()) {
            byte[] winner = {3, 4};
            Map<String, byte[]> other = new LinkedHashMap<>();
            other.put("nested", null);
            other.put("nested/file", new byte[]{1, 2});
            assertThrows(IOException.class, () -> guest.exchange("work", other, row -> {
                if (row.equals("PUBLISH\n")) {
                    try {
                        guest.put("work", Map.of("first", winner));
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }
                return row;
            }, () -> true));
            assertArrayEquals(winner, guest.get("work").get("first"));
            Path outside = Files.createDirectory(guest.root.resolve("outside"));
            Files.write(outside.resolve("file"), winner);
            guest.put("sample", other);
            Path nested = guest.base.resolve("sample/nested");
            assertThrows(IOException.class, () -> guest.exchange("sample", null, row -> {
                if (row.equals("CHECK\n")) {
                    Files.move(nested, guest.root.resolve("original"));
                    Files.createSymbolicLink(nested, outside);
                }
                return row;
            }, () -> true));
            assertTrue(Files.isSymbolicLink(nested));
            assertThrows(IOException.class, () -> guest.get("sample"));
            assertArrayEquals(winner, Files.readAllBytes(outside.resolve("file")));
        }
    }

    @Test(timeout = 60000) public void linuxRoundTripsFullBudgetAndEmptyDirectoriesAsDataOnly() throws Exception {
        roundTripBudget(false);
    }

    @Test(timeout = 90000) public void linuxUmlPacesEveryStageThroughEightMiB() throws Exception {
        roundTripBudget(true);
    }

    private void roundTripBudget(boolean uml) throws Exception {
        try (Guest guest = new Guest(uml)) {
            Map<String, byte[]> files = new LinkedHashMap<>();
            String path = "a".repeat(60);
            Random random = new Random(7);
            for (int i = 1; i <= 5; i++) files.put((path + "/").repeat(i - 1) + path, null);
            for (int i = 0; i < 2; i++) {
                byte[] data = new byte[ProjectRules.EACH];
                random.nextBytes(data);
                files.put((path + "/").repeat(5) + "b".repeat(59) + i, data);
            }
            files.put(".gitignore", new byte[0]);
            files.put(".editorconfig", new byte[0]);
            while (files.size() < ProjectRules.COUNT) {
                files.put((path + "/").repeat(5) + "e".repeat(57) + files.size(), null);
            }
            guest.put("Demo", files);
            Map<String, byte[]> result = guest.get("Demo");
            assertEquals(files.keySet(), result.keySet());
            files.forEach((key, data) -> assertArrayEquals(data, result.get(key)));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(guest.base.resolve("Demo"))));
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(guest.base.resolve("Demo/.gitignore"))));
            guest.put("blank", Map.of());
            assertTrue(guest.get("blank").isEmpty());
            guest.put("script", Map.of("run.sh", "touch executed\n".getBytes(US_ASCII)));
            assertFalse(Files.exists(guest.root.resolve("executed")));
            assertThrows(IOException.class, () -> guest.put("demo", Map.of()));
            assertThrows(IOException.class, () -> guest.put("blank", Map.of()));
        }
    }

    @Test(timeout = 30000) public void linuxMiBFileUsesOneCreditPerWindowAndSurvivesRepeatedHangups() throws Exception {
        roundTripMiB(false);
    }

    @Test(timeout = 45000) public void linuxUmlMiBFileSurvivesRepeatedHangupsAndKeepsLargeDownloads() throws Exception {
        roundTripMiB(true);
    }

    private void roundTripMiB(boolean uml) throws Exception {
        try (Guest guest = new Guest(uml)) {
            byte[] data = new byte[1024 * 1024];
            new Random(123).nextBytes(data);
            byte[] markers = "\0\003\004\r\nOE_PROJECT:DONE\nPUBLISH\nCHECK\n".getBytes(US_ASCII);
            System.arraycopy(markers, 0, data, 0, markers.length);
            Map<String, byte[]> files = Map.of("payload", data);
            int window = uml ? TerminalProjectProtocol.UML_WINDOW : TerminalProjectProtocol.WINDOW;
            int bytes = data.length + 8 + "payload".length();
            int[] sentBytes = {0};
            boolean[] sending = {false};
            boolean[] approved = {!withoutPython};
            guest.exchange("blob", files, row -> {
                if (row.startsWith("PUT ")) sending[0] = true;
                else if (sending[0] && !approved[0]) {
                    assertTrue(row.matches("ALLOW [0-9a-f]{64}\n"));
                    approved[0] = true;
                }
                else if (sending[0] && sentBytes[0] < bytes) {
                    assertEquals(Math.min(window, bytes - sentBytes[0]), row.length());
                    sentBytes[0] += row.length();
                }
                return row;
            }, () -> true);
            assertTrue(approved[0]);
            assertEquals(bytes, sentBytes[0]);

            for (int attempt = 1; attempt <= 3; attempt++) {
                int stop = attempt * window;
                int[] written = {0};
                sending[0] = false;
                assertThrows(IOException.class, () -> guest.exchange("cancel", files, row -> {
                    if (row.startsWith("PUT ")) sending[0] = true;
                    else if (sending[0] && row.length() == window && (written[0] += window) > stop) {
                        throw new IOException("disconnect");
                    }
                    return row;
                }, () -> true));
                assertEquals(stop + window, written[0]);
                guest.awaitCleanup();
                assertFalse(Files.exists(guest.base.resolve("cancel")));
                boolean[] dropped = {false};
                int downloadStop = attempt * TerminalProjectProtocol.WINDOW;
                assertThrows(IOException.class, () -> guest.exchange("blob", null, row -> {
                    if (row.equals("NEXT " + downloadStop + "\n")) {
                        dropped[0] = true;
                        throw new IOException("disconnect");
                    }
                    return row;
                }, () -> true));
                assertTrue(dropped[0]);
                guest.awaitCleanup();
                assertTrue(guest.hub.available());
            }
            int[] credits = {0};
            Map<String, byte[]> downloaded = guest.exchange("blob", null, row -> {
                if (row.startsWith("NEXT ")) {
                    assertEquals("NEXT " + credits[0]++ * TerminalProjectProtocol.WINDOW + "\n", row);
                }
                return row;
            }, () -> true);
            assertEquals(9, credits[0]);
            assertArrayEquals(data, downloaded.get("payload"));
            assertEquals(1, guest.base.toFile().list().length);
        }
    }

    @Test(timeout = 20000) public void linuxSplitsHeadersAndPathsAcrossWindows() throws Exception {
        try (Guest guest = new Guest()) {
            int window = TerminalProjectProtocol.WINDOW;
            Map<String, byte[]> files = Map.of("a", new byte[window - 9 - 3],
                    "b", new byte[window + 3 - 9 - 10], "child", new byte[]{1, 2});
            guest.put("boundary", files);
            var back = guest.get("boundary");
            files.forEach((key, value) -> assertArrayEquals(value, back.get(key)));
        }
    }

    @Test public void staleCreditStopsTheUploadBeforeTheNextWindow() {
        int window = TerminalProjectProtocol.WINDOW;
        Map<String, byte[]> files = Map.of("a", new byte[2 * window]);
        String wrongOffset = running() + "OE_PROJECT:NEXT 0\nOE_PROJECT:NEXT 0\n";
        assertThrows(IOException.class, () -> mock(wrongOffset).publish("work", files));
        String wire = sent.toString(ISO_8859_1);
        int start = wire.indexOf('\n', wire.indexOf("PUT work ")) + 1;
        assertTrue(start > 0);
        assertEquals(window, wire.length() - start);
    }

    @Test(timeout = 20000) public void linuxRejectsADamagedLengthBeforeGrantingCredit() throws Exception {
        try (Guest guest = new Guest()) {
            Map<String, byte[]> files = Map.of("a", new byte[100]);
            boolean[] requested = {false};
            assertThrows(IOException.class, () -> guest.exchange("demo", files, row -> {
                assertFalse("data after corrupted header", requested[0]);
                if (row.startsWith("PUT ")) {
                    requested[0] = true;
                    assertTrue(row.contains(" 109 "));
                    return row.replace(" 109 ", " 110 ");
                }
                return row;
            }, () -> true));
            assertTrue(requested[0]);
            assertFalse(Files.exists(guest.base.resolve("demo")));
        }
    }

    @Test(timeout = 20000) public void linuxRejectsLinksUnsafeNamesSpecialFilesAndOversizedTrees() throws Exception {
        try (Guest guest = new Guest()) {
            assertThrows(IOException.class, () -> guest.get("work"));
            assertFalse(Files.exists(guest.base));
            Path outside = Files.createDirectory(guest.root.resolve("outside"));
            Path file = Files.write(outside.resolve("original"), new byte[]{1});
            Files.createSymbolicLink(guest.base, outside);
            assertThrows(IOException.class, () -> guest.put("work", Map.of()));
            Files.delete(guest.base);
            guest.put("work", Map.of("nested", new byte[0]));
            Path project = guest.base.resolve("work");
            Path bad = project.resolve("other");
            Files.createSymbolicLink(bad, outside);
            assertThrows(IOException.class, () -> guest.get("work"));
            Files.delete(bad);
            Files.createLink(bad, file);
            assertThrows(IOException.class, () -> guest.get("work"));
            Files.delete(bad);
            assertEquals(0, new ProcessBuilder("mkfifo", bad.toString()).start().waitFor());
            assertThrows(IOException.class, () -> guest.get("work"));
            Files.delete(bad);
            for (String path : List.of(".env", ".git", ".ssh", "NESTED", "foo\nbar", "a..b", "a.")) {
                Files.createFile(project.resolve(path));
                assertThrows(IOException.class, () -> guest.get("work"));
                Files.delete(project.resolve(path));
            }
            Files.write(bad, new byte[ProjectRules.EACH + 1]);
            assertTrue(assertThrows(IOException.class, () -> guest.get("work")).getMessage().contains("4 MiB"));
            Files.delete(bad);
            byte[] full = new byte[ProjectRules.EACH];
            Files.write(project.resolve("nested"), full);
            Files.write(bad, full);
            Files.write(project.resolve("overflow"), new byte[]{1});
            assertTrue(assertThrows(IOException.class, () -> guest.get("work")).getMessage().contains("8 MiB"));
            Files.delete(project.resolve("overflow"));
            Files.delete(bad);
            Files.write(project.resolve("nested"), new byte[0]);
            for (int i = 0; i < ProjectRules.COUNT; i++) Files.createFile(project.resolve("extra" + i));
            assertThrows(IOException.class, () -> guest.get("work"));
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(file));
            assertEquals(1, outside.toFile().list().length);
            Files.setPosixFilePermissions(guest.base, PosixFilePermissions.fromString("rwxrwxrwx"));
            assertThrows(IOException.class, () -> guest.put("other", Map.of()));
        }
    }

    @Test(timeout = 20000) public void linuxRejectsSubstitutionDuringSnapshotAndAtPublish() throws Exception {
        try (Guest guest = new Guest()) {
            Map<String, byte[]> files = Map.of("x", new byte[]{1, 2, 3});
            guest.put("work", files);
            Path project = guest.base.resolve("work");
            assertThrows(IOException.class, () -> guest.exchange("work", null, row -> {
                if (row.equals("CHECK\n")) Files.write(project.resolve("x"), new byte[]{4, 5, 6});
                return row;
            }, () -> true));
            assertArrayEquals(new byte[]{4, 5, 6}, guest.get("work").get("x"));
            Path conflict = guest.base.resolve("race");
            assertThrows(IOException.class, () -> guest.exchange("race", files, row -> {
                if (row.equals("PUBLISH\n")) Files.createDirectory(conflict);
                return row;
            }, () -> true));
            assertEquals(0, conflict.toFile().list().length);
            assertThrows(IOException.class, () -> guest.exchange("changed", files, row -> {
                if (row.equals("PUBLISH\n")) {
                    Files.move(guest.base, guest.mount.resolve("old"));
                    Files.createDirectory(guest.base);
                }
                return row;
            }, () -> true));
            assertEquals(0, guest.base.toFile().list().length);
            assertEquals(2, guest.mount.resolve("old").toFile().list().length);
        }
    }

    @Test(timeout = 20000) public void linuxHangupSwitchAndWireCorruptionLeaveNoPartialProject() throws Exception {
        try (Guest guest = new Guest()) {
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put("src/main", new byte[]{1, 2, 3});
            files.put("src", null);
            assertThrows(IOException.class, () -> guest.exchange("demo", files, row -> {
                if (row.equals("PUBLISH\n")) throw new IOException("disconnect");
                return row;
            }, () -> true));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (guest.base.toFile().list().length != 0 && System.nanoTime() < until) Thread.sleep(5);
            assertEquals(0, guest.base.toFile().list().length);
            boolean[] active = {true};
            boolean[] sending = {false};
            assertThrows(IOException.class, () -> guest.exchange("demo", files, row -> {
                if (sending[0]) active[0] = false;
                if (row.startsWith("PUT ")) sending[0] = true;
                assertNotEquals("PUBLISH\n", row);
                return row;
            }, () -> active[0]));
            assertFalse(active[0]);
            assertThrows(IOException.class, () -> guest.exchange("demo", files,
                    row -> row.replace("PUT demo ", "PUT other "), () -> true));
            boolean[] sentHeader = {false};
            assertThrows(IOException.class, () -> guest.exchange("demo", files, row -> {
                if (sentHeader[0]) return "B" + row.substring(1);
                if (row.startsWith("PUT ")) sentHeader[0] = true;
                return row;
            }, () -> true));
            assertEquals(0, guest.base.toFile().list().length);
            assertTrue(guest.hub.available());
            guest.put("demo", files);
            assertArrayEquals(files.get("src/main"), guest.get("demo").get("src/main"));
        }
    }
}
