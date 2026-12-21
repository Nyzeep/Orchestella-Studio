package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Real login PTY and POSIX shell. The fixture has no system package manager or VM privileges. */
public class DebianSetupPtyTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private File file(String name) { return new File(temp.getRoot(), name); }

    @Before public void fixture() throws Exception {
        assumeTrue(new File("/usr/bin/script").canExecute() && new File("/bin/bash").canExecute()
                && new File("/usr/bin/python3").canExecute() && !"root".equals(System.getProperty("user.name")));
        Files.writeString(file("os-release").toPath(), "ID=debian\nVERSION_ID=\"13\"\n");
        Files.writeString(file("state").toPath(), "runtime=uml\nstatus=ready\n");
        Files.writeString(file("comm").toPath(), "systemd\n");
        Files.writeString(file("apt-fixture").toPath(), """
                #!/bin/sh
                case " $* " in
                  *" --print-uris "*) echo "'https://example.invalid/archive' git.deb 1234 checksum";;
                  *" update "*) touch updated;;
                  *" install git ") test -f updated && touch installed;;
                  *) exit 1;;
                esac
                """);
        assumeTrue(file("apt-fixture").setExecutable(true) && file("apt-fixture").canExecute());
    }

    private class Guest implements AutoCloseable {
        final Process shell;
        final DebianSetup setup;

        Guest() throws IOException {
            ProcessBuilder builder = new ProcessBuilder("/usr/bin/script", "-qefc",
                    "/bin/bash --norc --noprofile -i", "/dev/null").directory(temp.getRoot());
            builder.environment().put("SHELL", "/bin/sh");
            shell = builder.start();
            setup = new DebianSetup(shell.getInputStream(), new OutputStream() {
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] b) throws IOException {
                    String stage = new String(b, US_ASCII)
                            .replace("cd / ||", "cd . ||")
                            .replace("/etc/os-release", "os-release")
                            .replace("/var/lib/orchestella/provision/state", "state")
                            .replace("/proc/1/comm", "comm")
                            .replace("\"/mnt\"", "\"mnt\"")
                            .replace("/etc/apt/", "./")
                            .replace("$(id -u)", "0")
                            .replace("apt-get", "./apt-fixture")
                            .replace("probe git --version", "probe test -f installed")
                            .replace("probe editor", "probe true");
                    shell.getOutputStream().write(stage.getBytes(US_ASCII));
                    shell.getOutputStream().flush();
                }
            }, () -> true);
        }

        @Override public void close() throws Exception {
            shell.destroy();
            if (!shell.waitFor(3, TimeUnit.SECONDS)) shell.destroyForcibly();
        }
    }

    @Test(timeout = 20000) public void probesInstallsRechecksAndReusesTheResult() throws Exception {
        assumeTrue(new ProcessBuilder("/usr/bin/python3", "-ISB", "-c", "import ensurepip; ensurepip.version()")
                .start().waitFor() == 0);
        DebianSetup.Report plan;
        try (Guest guest = new Guest()) {
            plan = guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT);
            assertEquals(List.of("git"), plan.missing);
            assertEquals(1234, plan.downloadBytes);
            assertFalse(file("updated").exists());
        }
        try (Guest guest = new Guest()) {
            assertTrue(guest.setup.install(plan).missing.isEmpty());
        }
        Files.delete(file("apt-fixture").toPath());
        try (Guest guest = new Guest()) {
            assertTrue(guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT).missing.isEmpty());
        }
    }

    @Test(timeout = 20000) public void refusesUnsignedSourceOverridesBeforeRefresh() throws Exception {
        Files.writeString(file("sources.list").toPath(), "deb [trusted=yes] https://example.invalid stable main\n");
        DebianSetup.Report plan;
        try (Guest guest = new Guest()) {
            plan = guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT);
        }
        try (Guest guest = new Guest()) {
            var problem = assertThrows(DebianSetup.Problem.class, () -> guest.setup.install(plan));
            assertTrue(problem.getMessage().contains("签名"));
        }
        assertFalse(file("updated").exists());
    }

    @Test(timeout = 20000) public void startsOnlyOriginalNotesAndChecksTheRunningDatabase() throws Exception {
        try (ServerSocket available = new ServerSocket(8001, 1, InetAddress.getByName("127.0.0.1"))) {
            assertEquals(8001, available.getLocalPort());
        } catch (IOException busy) {
            assumeTrue("loopback test port unavailable", false);
        }
        byte[] original = ProjectTemplates.INSTANCE.available(false).stream()
                .filter(t -> t.getName().equals("notes-api")).findFirst().orElseThrow()
                .getFiles().get("server.py");
        String name = "notes-api-af0012";
        File directory = temp.newFolder("mnt", "exchange", name);
        File source = new File(directory, "server.py");
        Files.write(source.toPath(), original);
        try (Guest guest = new Guest()) {
            guest.setup.startNotes(name, original);
            try (Guest monitor = new Guest()) {
                assertEquals(DebianSetup.Api.UP, monitor.setup.inspect(DebianSetup.Profile.SERVER).api);
            }
            assertTrue(new File(directory, "notes.sqlite3").isFile());
            guest.setup.stopNotes();
        }
        assertThrows(IOException.class, () -> new Socket("127.0.0.1", 8001).close());
        Files.writeString(source.toPath(), "open('changed','w').close()");
        try (Guest guest = new Guest()) {
            assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original));
        }
        assertFalse(new File(directory, "changed").exists());
    }
}
