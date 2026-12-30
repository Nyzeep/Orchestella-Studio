package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Real PTY and isolated Python. No package install or elevated host permissions. */
public class WebLabPtyTest {
    private static final String USER = System.getProperty("user.name");
    private static final WebLabGuest.Target NAME = new WebLabGuest.Target(USER, "web-lab-1beefa", "public/index.html");
    private static final byte[] PAGE = "<h1>第一版</h1>".getBytes(UTF_8);
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path root;
    private Path index;

    @Before public void project() throws Exception {
        assumeTrue(new File("/usr/bin/script").canExecute() && new File("/usr/bin/python3").canExecute()
                && !"root".equals(System.getProperty("user.name")));
        root = temp.getRoot().toPath();
        Path project = Files.createDirectories(root.resolve("oe-projects").resolve(NAME.name()));
        Files.setPosixFilePermissions(project.getParent(), java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        index = Files.createDirectories(project.resolve("public")).resolve("index.html");
        Files.write(index, PAGE);
        Files.write(project.resolve("run.sh"), "touch should-not-run".getBytes(UTF_8));
        Files.write(project.resolve("public/http.py"), "raise Exception()".getBytes(UTF_8));
        Files.write(root.resolve("http.py"), "raise Exception()".getBytes(UTF_8));
    }

    private class Guest implements AutoCloseable {
        final Process proc;
        final WebLabGuest web;
        boolean dropStart;
        boolean dropVerify;
        boolean dropStop;
        boolean disconnected;
        Guest() throws Exception {
            var builder = new ProcessBuilder("/usr/bin/script", "-qefc", "/bin/sh -i", "/dev/null")
                    .directory(root.toFile());
            builder.environment().clear();
            builder.environment().put("PATH", "/usr/bin:/bin");
            proc = builder.start();
            web = new WebLabGuest(new java.io.FilterInputStream(proc.getInputStream()) {
                @Override public int read(byte[] data, int offset, int count) throws IOException {
                    if (disconnected) throw new IOException("cancelled wait");
                    return super.read(data, offset, count);
                }
            }, new OutputStream() {
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] bytes) throws IOException {
                    assertTrue(bytes.length <= 2048);
                    if (new String(bytes, UTF_8).startsWith("exec /bin/sh")) {
                        // Simulate just the two trusted root-owned ancestors in
                        // this unprivileged namespace. The real loader and all
                        // project, file and account checks are unchanged.
                        bytes = new String(bytes, UTF_8).replace(" /mnt ", " . ")
                                .replace("exec(code)", "exec(code.replace(b\"need(pos or info.st_uid == 0)\","
                                        + "b\"need(pos or info.st_uid == os.geteuid())\")"
                                        + ".replace(b\"os.fstat(etc).st_uid == 0 and safe(os.fstat(etc))\","
                                        + "b\"not os.fstat(etc).st_mode & 0o022\"))").getBytes(UTF_8);
                    }
                    proc.getOutputStream().write(bytes);
                    proc.getOutputStream().flush();
                    String command = new String(bytes, UTF_8);
                    if ((dropStart && command.startsWith("START ")) || (dropVerify && command.equals("VERIFY\n"))
                            || (dropStop && command.equals("STOP\n"))) {
                        disconnected = true;
                    }
                }
            }, () -> true);
        }
        @Override public void close() throws Exception {
            proc.getOutputStream().close();
            if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly();
        }
    }

    @Test(timeout = 15000) public void cancellingAfterStartStillOwnsThePidAndDrainsLateReadyBeforeStop() throws Exception {
        try (Guest guest = new Guest()) {
            guest.dropStart = true;
            assertThrows(IOException.class, () -> guest.web.start(NAME, PAGE));
            int pid = guest.web.pendingPid();
            assertTrue(pid > 1);
            try (Guest check = new Guest()) {
                assertThrows(IOException.class, () -> check.web.verifyStopped(pid));
            }
            guest.disconnected = false;
            guest.web.stop();
            assertEquals(0, guest.web.pendingPid());
        }
    }

    @Test(timeout = 10000) public void interruptedVerificationCanStillDrainItsProofAndStop() throws Exception {
        try (Guest guest = new Guest()) {
            var ticket = guest.web.start(NAME, PAGE);
            guest.dropVerify = true;
            assertThrows(IOException.class, () -> guest.web.confirm(ticket));
            assertTrue(guest.web.pendingPid() > 1);
            guest.disconnected = false;
            guest.web.stop();
            assertEquals(0, guest.web.pendingPid());
        }
    }

    @Test(timeout = 15000) public void lostStopRequiresProcessExitAndVacantPortTogether() throws Exception {
        int pid;
        try (Guest guest = new Guest()) {
            guest.web.start(NAME, PAGE);
            guest.dropStop = true;
            assertThrows(IOException.class, guest.web::stop);
            pid = guest.web.pendingPid();
            assertTrue(pid > 1);
            assertTrue(guest.proc.waitFor(3, TimeUnit.SECONDS));
        }
        try (ServerSocket occupied = new ServerSocket(); Guest check = new Guest()) {
            occupied.setReuseAddress(true);
            occupied.bind(new InetSocketAddress("127.0.0.1", 8000));
            assertThrows(IOException.class, () -> check.web.verifyStopped(pid));
        }
        try (Guest check = new Guest()) { check.web.verifyStopped(pid); }
    }

    @Test(timeout = 20000) public void savePreviewStopAndReopenSameProject() throws Exception {
        byte[] changed = "<p>在手机上保存</p>".getBytes(UTF_8);
        var mode = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Files.setPosixFilePermissions(index, mode);
        try (Guest editor = new Guest()) {
            editor.web.save(NAME, PAGE, changed);
        }
        assertArrayEquals(changed, Files.readAllBytes(index));
        assertEquals(mode, Files.getPosixFilePermissions(index));
        for (int pass = 0; pass < 2; pass++) {
            try (Guest guest = new Guest()) {
                var ticket = guest.web.start(NAME, changed);
                guest.web.confirm(ticket);
                assertThrows(IOException.class, () -> guest.web.confirm(ticket));
                assertArrayEquals(changed, ticket.read(8000, changed));
                assertThrows(IOException.class, () -> ticket.read(8000, new byte[changed.length]));
                var noAuth = (HttpURLConnection) new URL("http://127.0.0.1:8000/").openConnection(Proxy.NO_PROXY);
                try {
                    assertEquals(403, noAuth.getResponseCode());
                } finally { noAuth.disconnect(); }
                guest.web.stop();
                assertThrows(IOException.class, () -> new Socket("127.0.0.1", 8000).close());
            }
        }
        assertFalse(Files.exists(index.getParent().getParent().resolve("should-not-run")));
    }

    @Test(timeout = 15000) public void consentCannotFollowAnEditedOrReplacedPage() throws Exception {
        try (Guest guest = new Guest()) {
            var ticket = guest.web.start(NAME, PAGE);
            Files.write(index, "<p>updated</p>".getBytes(UTF_8));
            assertThrows(WebLabGuest.Problem.class, () -> guest.web.confirm(ticket));
            assertTrue(guest.web.pendingPid() > 1);
            guest.web.stop();
        }
        Files.write(index, PAGE);
        try (Guest guest = new Guest()) {
            var ticket = guest.web.start(NAME, PAGE);
            Files.move(index, index.resolveSibling("old.html"));
            Files.write(index, PAGE);
            assertThrows(WebLabGuest.Problem.class, () -> guest.web.confirm(ticket));
            guest.web.stop();
        }
    }

    @Test(timeout = 15000) public void busyPortIsNeverTakenOverAndStaleSaveDoesNotOverwrite() throws Exception {
        try (ServerSocket occupied = new ServerSocket(); Guest guest = new Guest()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 8000));
            assertThrows(IOException.class, () -> guest.web.start(NAME, PAGE));
            assertFalse(occupied.isClosed());
        }
        try (Guest guest = new Guest()) {
            assertThrows(IOException.class, () -> guest.web.save(NAME, new byte[]{1}, new byte[]{2}));
        }
        assertArrayEquals(PAGE, Files.readAllBytes(index));
    }

    @Test(timeout = 20000) public void chineseCopyUsesOnlyItsDeclaredEntryAndOrdinaryOwner() throws Exception {
        var selected = new WebLabGuest.Target(USER, "示例项目", "index.html");
        var folder = Files.createDirectory(root.resolve("oe-projects").resolve(selected.name()));
        var body = ("<h1>工作站</h1>" + "字".repeat(60000)).getBytes(UTF_8);
        Files.write(folder.resolve("index.html"), body);
        Files.createSymbolicLink(folder.resolve("public"), index.getParent());
        try (Guest guest = new Guest()) {
            assertTrue(guest.web.authorize(selected).matches("[0-9a-f]{64}"));
        }
        try (Guest guest = new Guest()) {
            var wrong = new WebLabGuest.Target("other_user", selected.name(), selected.entry());
            assertThrows(IOException.class, () -> guest.web.authorize(wrong));
        }
        try (Guest guest = new Guest()) {
            var wrong = new WebLabGuest.Target(USER, selected.name(), NAME.entry());
            assertThrows(IOException.class, () -> guest.web.start(wrong, PAGE));
        }
        try (Guest guest = new Guest()) {
            var ticket = guest.web.start(selected, body);
            assertArrayEquals(body, ticket.read(8000, body));
            guest.web.stop();
        }
        try (Guest guest = new Guest()) {
            guest.web.save(selected, body, PAGE);
        }
        assertArrayEquals(PAGE, Files.readAllBytes(folder.resolve("index.html")));
        assertArrayEquals(PAGE, Files.readAllBytes(index));
        Files.createLink(folder.resolve("alias"), folder.resolve("index.html"));
        try (Guest guest = new Guest()) {
            assertThrows(IOException.class, () -> guest.web.authorize(selected));
        }
    }

    @Test(timeout = 15000) public void noLinkedIndexOrProjectEscape() throws Exception {
        Path outside = Files.move(index, root.resolve("elsewhere"));
        Files.createSymbolicLink(index, outside);
        try (Guest guest = new Guest()) {
            assertThrows(IOException.class, () -> guest.web.start(NAME, PAGE));
        }
        try (Guest guest = new Guest()) {
            assertThrows(IOException.class, () -> guest.web.save(NAME, PAGE, new byte[]{1}));
        }
        assertArrayEquals(PAGE, Files.readAllBytes(outside));
        assertFalse(WebLabGuest.valid("web-lab-1beefa/../secret"));
        assertFalse(WebLabGuest.valid("web-lab-1beefa;exit"));
    }

    @Test(timeout = 15000) public void readOnlyStillPreviewsButCannotSave() throws Exception {
        assertTrue(index.toFile().setReadOnly());
        try (Guest editor = new Guest()) {
            assertThrows(WebLabGuest.Problem.class, () -> editor.web.save(NAME, PAGE, new byte[]{2}));
        }
        try (Guest guest = new Guest()) {
            var ticket = guest.web.start(NAME, PAGE);
            assertArrayEquals(PAGE, ticket.read(8000, PAGE));
            guest.web.stop();
        }
        assertArrayEquals(PAGE, Files.readAllBytes(index));
    }
}
