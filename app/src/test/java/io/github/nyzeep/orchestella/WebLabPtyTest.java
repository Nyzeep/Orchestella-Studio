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
    private static final String NAME = "web-lab-1beefa";
    private static final byte[] PAGE = "<h1>第一版</h1>".getBytes(UTF_8);
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Path root;
    private Path index;

    @Before public void project() throws Exception {
        assumeTrue(new File("/usr/bin/script").canExecute() && new File("/usr/bin/python3").canExecute()
                && !"root".equals(System.getProperty("user.name")));
        root = temp.getRoot().toPath();
        Path project = Files.createDirectories(root.resolve("exchange").resolve(NAME));
        index = Files.createDirectories(project.resolve("public")).resolve("index.html");
        Files.write(index, PAGE);
        Files.write(project.resolve("run.sh"), "touch should-not-run".getBytes(UTF_8));
        Files.write(project.resolve("public/http.py"), "raise Exception()".getBytes(UTF_8));
        Files.write(root.resolve("http.py"), "raise Exception()".getBytes(UTF_8));
    }

    private class Guest implements AutoCloseable {
        final Process proc;
        final WebLabGuest web;
        Guest() throws Exception {
            var builder = new ProcessBuilder("/usr/bin/script", "-qefc", "/bin/sh -i", "/dev/null")
                    .directory(root.toFile());
            builder.environment().clear();
            builder.environment().put("PATH", "/usr/bin:/bin");
            proc = builder.start();
            web = new WebLabGuest(proc.getInputStream(), new OutputStream() {
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] bytes) throws IOException {
                    assertTrue(bytes.length <= 2048);
                    if (new String(bytes, UTF_8).startsWith("exec /bin/sh")) {
                        bytes = new String(bytes, UTF_8).replace(" /mnt ", " . ").getBytes(UTF_8);
                    }
                    proc.getOutputStream().write(bytes);
                    proc.getOutputStream().flush();
                }
            }, () -> true);
        }
        @Override public void close() throws Exception {
            proc.getOutputStream().close();
            if (!proc.waitFor(2, TimeUnit.SECONDS)) proc.destroyForcibly();
        }
    }

    @Test(timeout = 20000) public void savePreviewStopAndReopenSameProject() throws Exception {
        byte[] changed = "<p>在手机上保存</p>".getBytes(UTF_8);
        try (Guest editor = new Guest()) {
            editor.web.save(NAME, PAGE, changed);
        }
        assertArrayEquals(changed, Files.readAllBytes(index));
        for (int pass = 0; pass < 2; pass++) {
            try (Guest guest = new Guest()) {
                var ticket = guest.web.start(NAME, changed);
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
