package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Real guest mux, forkpty, shell and Python. Stub package operations in an unprivileged fixture. */
public class DebianSetupPtyTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private Process server;
    private TerminalPtyHub hub;
    private ServerWorkspacePolicy selected = ServerWorkspacePolicy.DEBIAN;
    private boolean simulateGuestAdmin = true;

    private File file(String name) { return new File(temp.getRoot(), name); }

    private static void writeFixture(Path target, String value) throws IOException {
        Files.write(target, value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Before public void fixture() throws Exception {
        assumeTrue(new File("/usr/bin/cc").canExecute() && new File("/bin/bash").canExecute()
                && new File("/usr/bin/python3").canExecute() && !"root".equals(System.getProperty("user.name")));
        Path source = Path.of("guest-assets/agent/terminal-pty.c");
        if (!Files.isRegularFile(source)) source = Path.of("..").resolve(source);
        assumeTrue(Files.isRegularFile(source));
        writeFixture(file("os-release").toPath(), "ID=debian\nVERSION_ID=\"13\"\n");
        writeFixture(file("state").toPath(), "runtime=uml\nstatus=ready\n");
        writeFixture(file("comm").toPath(), "systemd\n");
        writeFixture(file("apt-fixture").toPath(), """
                #!/bin/sh
                case " $* " in
                  *" --print-uris "*) echo "'https://example.invalid/archive' git.deb 1234 checksum";;
                  *" update "*) test ! -f offline && touch updated;;
                  *" install git ") test -f updated && touch installed;;
                  *) exit 1;;
                esac
                """);
        assumeTrue(file("apt-fixture").setExecutable(true) && file("apt-fixture").canExecute());
        String mux = file("test-mux").getAbsolutePath();
        assertEquals(0, new ProcessBuilder("/usr/bin/cc", "-DPTY_TEST", source.toString(), "-o",
                mux, "-lutil").inheritIO().start().waitFor());
        ProcessBuilder builder = new ProcessBuilder(mux).directory(temp.getRoot());
        builder.environment().clear();
        builder.environment().put("HOME", temp.getRoot().toString());
        builder.environment().put("PATH", "/usr/bin:/bin");
        server = builder.start();
        hub = new TerminalPtyHub(server.getInputStream(), server.getOutputStream(), server.getOutputStream());
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!hub.available() && System.nanoTime() < until) Thread.sleep(5);
        assertTrue(hub.available());
    }

    @After public void closeMux() throws Exception {
        if (hub != null) hub.close();
        if (server != null && !server.waitFor(3, TimeUnit.SECONDS)) server.destroyForcibly();
    }

    private class Guest implements AutoCloseable {
        final ExecutionSession port;
        final DebianSetup setup;
        int outstanding;

        Guest() throws Exception {
            this(selected);
        }

        Guest(ServerWorkspacePolicy release) throws Exception {
            port = hub.open(132, 32);
            setup = new DebianSetup(new FilterInputStream(port.terminalOutput()) {
                @Override public int read(byte[] b, int off, int n) throws IOException {
                    int count = super.read(b, off, n);
                    if (count > 0) outstanding = 0;
                    return count;
                }
            }, new OutputStream() {
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] b) throws IOException {
                    outstanding += b.length;
                    assertTrue("no unacknowledged UML burst above 2 KiB", outstanding <= 2048);
                    String stage = new String(b, US_ASCII)
                            .replace("cd / ||", "cd . ||")
                            .replace("/etc/os-release", "os-release")
                            .replace("/var/lib/orchestella/provision/state", "state")
                            .replace("/proc/1/comm", "comm")
                            .replace("\"/mnt\"", "\"mnt\"")
                            .replace("/etc/apt/", "./")
                            .replace("$(id -u)", simulateGuestAdmin ? "0" : "$(id -u)")
                            .replace("apt-get", "./apt-fixture")
                            .replace("systemctl is-active", file("unit-fixture").exists()
                                    ? "./unit-fixture is-active" : "systemctl is-active")
                            .replace("probe git --version", simulateGuestAdmin
                                    ? "probe test -f installed" : "probe git --version")
                            .replace("probe editor", simulateGuestAdmin ? "probe true" : "probe editor");
                    port.terminalInput().write(stage.getBytes(US_ASCII));
                }
            }, () -> true, release);
        }

        @Override public void close() { port.close(); }
    }

    @Test(timeout = 20000) public void probesInstallsRechecksAndReusesTheResult() throws Exception {
        assumeTrue(new File("/usr/bin/git").canExecute());
        assumeTrue(new ProcessBuilder("/usr/bin/python3", "-ISB", "-c", "import ensurepip; ensurepip.version()")
                .start().waitFor() == 0);
        DebianSetup.Report plan;
        try (Guest guest = new Guest()) {
            plan = guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT);
            assertEquals(List.of("git"), plan.missing);
            assertEquals(1234, plan.downloadBytes);
            assertFalse(file("updated").exists());
        }
        Files.createFile(file("offline").toPath());
        try (Guest guest = new Guest()) {
            var interrupted = assertThrows(DebianSetup.Problem.class, () -> guest.setup.install(plan));
            assertTrue(interrupted.getMessage().contains("网络"));
            assertFalse(file("installed").exists());
        }
        Files.delete(file("offline").toPath());
        try (Guest guest = new Guest()) {
            assertTrue(guest.setup.install(plan).missing.isEmpty());
        }
        Files.delete(file("apt-fixture").toPath());
        try (Guest guest = new Guest()) {
            assertTrue(guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT).missing.isEmpty());
        }
    }

    @Test(timeout = 15000) public void ordinarySecondaryShellCanInspectButCannotInstall() throws Exception {
        DebianSetup.Report plan;
        try (Guest guest = new Guest()) {
            plan = guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT);
        }
        simulateGuestAdmin = false; // fixture() requires an actual unprivileged Linux account.
        try (Guest guest = new Guest()) {
            var inspection = guest.setup.inspect(DebianSetup.Profile.SERVER);
            assertEquals(DebianSetup.Profile.SERVER, inspection.profile);
            assertFalse(inspection.admin || inspection.canStartNotes() || inspection.canInstall());
        }
        try (Guest guest = new Guest()) {
            var denied = assertThrows(DebianSetup.Problem.class, () -> guest.setup.install(plan));
            assertTrue(denied.getMessage().contains("管理员"));
        }
        assertFalse(file("updated").exists());
        assertFalse(file("installed").exists());
    }

    @Test(timeout = 15000) public void ordinaryResoluteReadsUnitsWithoutRunningAnAptPlanOrWritingFiles() throws Exception {
        selected = ServerWorkspacePolicy.RESOLUTE;
        simulateGuestAdmin = false;
        writeFixture(file("os-release").toPath(), "ID=ubuntu\nVERSION_ID=\"26.04\"\n");
        writeFixture(file("apt-fixture").toPath(), "#!/bin/sh\ntouch apt-invoked\nexit 1\n");
        writeFixture(file("unit-fixture").toPath(), """
                #!/bin/sh
                case "$*" in
                    'is-active docker.service') echo active; exit 0;;
                    'is-active ssh.service') echo inactive; exit 3;;
                    'is-active ssh.socket') echo active; exit 1;;
                    *) touch unexpected-unit-call; exit 1;;
                esac
                """);
        assertTrue(file("unit-fixture").setExecutable(true));
        try (Guest guest = new Guest()) {
            var report = guest.setup.inspect(DebianSetup.Profile.SERVER);
            assertFalse(report.admin || report.canStartNotes() || report.canInstall());
            assertEquals(DebianSetup.UnitState.ACTIVE, report.docker);
            assertEquals(DebianSetup.UnitState.INACTIVE, report.ssh);
            assertEquals(DebianSetup.UnitState.UNKNOWN, report.sshSocket);
            assertEquals(DebianSetup.Api.UNKNOWN, report.api);
        }
        try (Guest guest = new Guest()) {
            var report = guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT);
            assertFalse(report.canInstall() || report.projectVerified());
            if (new File("/usr/bin/git").canExecute()) {
                assertFalse(report.missing.contains("git") || report.unknown.contains("git"));
            }
        }
        try (Guest guest = new Guest()) {
            var issue = assertThrows(DebianSetup.Problem.class,
                    () -> guest.setup.startNotes("notes-api-ab1234", new byte[0]));
            assertTrue(issue.getMessage().contains("管理员"));
        }
        assertFalse(file("apt-invoked").exists());
        assertFalse(file("unexpected-unit-call").exists());
        assertFalse(file("mnt").exists());
    }

    @Test(timeout = 15000) public void ordinaryInspectionStillRequiresTheMatchingUmlGuest() throws Exception {
        simulateGuestAdmin = false;
        try (Guest guest = new Guest(ServerWorkspacePolicy.RESOLUTE)) {
            var issue = assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.SERVER));
            assertTrue(issue.getMessage().contains("Ubuntu 26.04.1"));
        }
        writeFixture(file("state").toPath(), "runtime=qemu\nstatus=ready\n");
        try (Guest guest = new Guest()) {
            var issue = assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT));
            assertTrue(issue.getMessage().contains("基础系统"));
        }
    }

    @Test(timeout = 15000) public void ubuntuServerInspectionNeedsNoInstallOrServiceChange() throws Exception {
        for (var release : List.of(ServerWorkspacePolicy.NOBLE, ServerWorkspacePolicy.RESOLUTE)) {
            var version = release == ServerWorkspacePolicy.NOBLE ? "24.04" : "26.04";
            writeFixture(file("os-release").toPath(), "ID=ubuntu\nVERSION_ID=\"" + version + "\"\n");
            try (Guest guest = new Guest(release)) {
                assertEquals(DebianSetup.Profile.SERVER, guest.setup.inspect(DebianSetup.Profile.SERVER).profile);
            }
            try (Guest guest = new Guest()) {
                assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.SERVER));
            }
        }
        for (String invalid : List.of("26.04", "24x04", "24.04\nID=debian")) {
            writeFixture(file("os-release").toPath(), "ID=ubuntu\nVERSION_ID=" + invalid + "\n");
            try (Guest guest = new Guest(ServerWorkspacePolicy.NOBLE)) {
                assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.SERVER));
            }
        }
        assertFalse(file("updated").exists());
        assertFalse(file("installed").exists());
    }

    @Test(timeout = 15000) public void rejectsOtherLinuxImagesAndOtherRuntimeMarkers() throws Exception {
        writeFixture(file("os-release").toPath(), "ID=debian\nVERSION_ID=\"12\"\n");
        try (Guest guest = new Guest()) {
            var issue = assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.SERVER));
            assertTrue(issue.getMessage().contains("Debian 13"));
        }
        writeFixture(file("os-release").toPath(), "ID=debian\nVERSION_ID=13\n");
        writeFixture(file("state").toPath(), "runtime=qemu\nstatus=ready\n");
        try (Guest guest = new Guest()) {
            var issue = assertThrows(DebianSetup.Problem.class, () -> guest.setup.inspect(DebianSetup.Profile.DEVELOPMENT));
            assertTrue(issue.getMessage().contains("基础系统"));
        }
        assertFalse(file("updated").exists());
    }

    @Test(timeout = 20000) public void refusesUnsignedSourceOverridesBeforeRefresh() throws Exception {
        writeFixture(file("sources.list").toPath(), "deb [trusted=yes] https://example.invalid stable main\n");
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

    @Test(timeout = 20000) public void ubuntuCanStopResumeAndBackUpOnlyItsOwnNotes() throws Exception {
        selected = ServerWorkspacePolicy.RESOLUTE;
        writeFixture(file("os-release").toPath(), "ID=ubuntu\nVERSION_ID=\"26.04\"\n");
        exerciseNotes();
    }

    @Test(timeout = 20000) public void startsOnlyOriginalNotesAndChecksTheRunningDatabase() throws Exception {
        exerciseNotes();
    }

    private void exerciseNotes() throws Exception {
        try (ServerSocket available = new ServerSocket(8001, 1, InetAddress.getByName("127.0.0.1"))) {
            assertEquals(8001, available.getLocalPort());
        } catch (IOException busy) {
            assumeTrue("loopback test port unavailable", false);
        }
        ProjectTemplate notes = ProjectTemplates.INSTANCE.available(false).stream()
                .filter(t -> t.getName().equals("notes-api")).findFirst().orElseThrow();
        byte[] original = notes.getFiles().get("server.py");
        String name = "notes-api-af0012";
        Path mount = temp.newFolder("mnt").toPath();
        Files.setPosixFilePermissions(mount, PosixFilePermissions.fromString("rwx------"));
        File directory = mount.resolve("exchange").resolve(name).toFile();
        File source = new File(directory, "server.py");
        ExecutionSession transfer = hub.openTransfer(132, 32);
        try {
            OutputStream toGuest = new OutputStream() {
                boolean bootstrap = true;
                @Override public void write(int b) { throw new AssertionError(); }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    if (bootstrap) {
                        String prepare = new String(b, off, len, US_ASCII);
                        assertTrue(prepare.contains(" /mnt "));
                        transfer.terminalInput().write(prepare.replace(" /mnt ", " ./mnt ").getBytes(US_ASCII));
                        bootstrap = false;
                    } else transfer.terminalInput().write(b, off, len);
                }
            };
            new TerminalProjectProtocol(transfer.terminalOutput(), toGuest, () -> true, true)
                    .publish(name, notes.getFiles());
        } finally { transfer.close(); }
        assertFalse(new File(directory, "notes.sqlite3").exists());
        try (ServerSocket occupied = new ServerSocket(8001, 1, InetAddress.getByName("127.0.0.1"));
                Guest guest = new Guest()) {
            var busy = assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original));
            assertTrue(busy.getMessage(), busy.getMessage().contains("8001 已被占用"));
            assertFalse(new File(directory, "notes.sqlite3").exists());
            assertFalse(occupied.isClosed());
        }
        String first;
        try (Guest guest = new Guest()) {
            first = guest.setup.startNotes(name, original);
            try (Guest monitor = new Guest()) {
                var state = monitor.setup.inspect(DebianSetup.Profile.SERVER);
                assertEquals(DebianSetup.Api.UP, state.api);
                assertTrue(state.serving(first));
                assertFalse(state.serving(null));
            }
            checkNotebook(directory, true);
            assertTrue(new File(directory, "notes.sqlite3").isFile());
            String backup = "notes-backup-abc123";
            try (Guest copy = new Guest()) {
                assertEquals(1, copy.setup.backupNotes(name, backup));
            }
            var savedDb = directory.toPath().resolveSibling(backup).resolve("notes.sqlite3");
            assertTrue(Files.isRegularFile(savedDb));
            var verify = new ProcessBuilder("/usr/bin/python3", "-ISB", "-c",
                    "import sqlite3,sys; db=sqlite3.connect(sys.argv[1]); "
                            + "assert db.execute('SELECT body FROM notes').fetchall()==[('example',)]",
                    savedDb.toString()).start();
            assertTrue(verify.waitFor(4, TimeUnit.SECONDS));
            assertEquals(0, verify.exitValue());
            try (Guest copy = new Guest()) {
                assertThrows(DebianSetup.Problem.class, () -> copy.setup.backupNotes(name, backup));
            }
            checkNotebook(directory, false);
            guest.setup.stopNotes();
        }
        assertThrows(IOException.class, () -> new Socket("127.0.0.1", 8001).close());
        try (Guest guest = new Guest()) {
            String next = guest.setup.startNotes(name, original, true);
            try (Guest monitor = new Guest()) {
                var state = monitor.setup.inspect(DebianSetup.Profile.SERVER);
                assertFalse("a second listener must not revive the old run", state.serving(first));
                assertTrue(state.serving(next));
            }
            checkNotebook(directory, false);
            // Abrupt terminal teardown must release the child listener too.
        }
        try (Guest monitor = new Guest()) {
            assertEquals(DebianSetup.Api.CLOSED, monitor.setup.inspect(DebianSetup.Profile.SERVER).api);
        }
        try (Guest guest = new Guest()) {
            guest.setup.startNotes(name, original);
            // The server can exit independently of the Android stop action.
            guest.port.terminalInput().write(3);
            guest.port.waitFor();
            try (Guest monitor = new Guest()) {
                assertTrue(monitor.setup.inspect(DebianSetup.Profile.SERVER).canStartNotes());
            }
        }
        try (Guest guest = new Guest()) {
            var missing = assertThrows(DebianSetup.Problem.class,
                    () -> guest.setup.startNotes("notes-api-000000", original));
            assertTrue(missing.getMessage().contains("找不到"));
        }
        assertFalse(mount.resolve("exchange/notes-api-000000").toFile().exists());
        var db = directory.toPath().resolve("notes.sqlite3");
        var saved = Files.move(db, directory.toPath().resolve("saved.sqlite3"));
        try (Guest guest = new Guest()) {
            var missing = assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original, true));
            assertTrue(missing.getMessage().contains("数据库"));
        }
        assertFalse("resume must never create an empty replacement", Files.exists(db));
        Files.createFile(db);
        try (Guest guest = new Guest()) {
            assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original, true));
        }
        assertEquals("resume must not initialize a different database", 0, Files.size(db));
        Files.delete(db);
        Files.move(saved, db);
        Path link = Files.createSymbolicLink(directory.toPath().resolve("notes.sqlite3-wal"), file("outside").toPath());
        try (Guest guest = new Guest()) {
            assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original));
        }
        assertFalse(file("outside").exists());
        Files.delete(link);
        writeFixture(source.toPath(), "open('changed','w').close()");
        try (Guest guest = new Guest()) {
            assertThrows(DebianSetup.Problem.class, () -> guest.setup.startNotes(name, original));
        }
        assertFalse(new File(directory, "changed").exists());
    }

    @Test(timeout = 15000) public void onlineBackupIncludesCommittedWalPagesOnly() throws Exception {
        var folder = temp.newFolder("mnt", "exchange", "notes-api-abc987");
        Process writer = new ProcessBuilder("/usr/bin/python3", "-ISBu", "-c", """
                import sqlite3, sys
                db = sqlite3.connect("notes.sqlite3")
                assert db.execute("PRAGMA journal_mode=WAL").fetchone() == ("wal",)
                db.execute("CREATE TABLE notes(id INTEGER PRIMARY KEY, body TEXT NOT NULL)")
                db.execute("INSERT INTO notes(body) VALUES ('committed')")
                db.commit()
                db.execute("INSERT INTO notes(body) VALUES ('writing')")
                print("ready")
                sys.stdin.readline()
                """).directory(folder).start();
        try {
            assertEquals('r', writer.getInputStream().read());
            try (Guest guest = new Guest()) {
                assertEquals(1, guest.setup.backupNotes(folder.getName(), "notes-backup-abcd99"));
            }
            var snapshot = folder.toPath().resolveSibling("notes-backup-abcd99").resolve("notes.sqlite3");
            var read = new ProcessBuilder("/usr/bin/python3", "-ISB", "-c",
                    "import sqlite3,sys; db=sqlite3.connect('file:'+sys.argv[1]+'?immutable=1',uri=True); "
                            + "assert db.execute('SELECT body FROM notes').fetchall()==[('committed',)]",
                    snapshot.toString()).start();
            assertTrue(read.waitFor(4, TimeUnit.SECONDS));
            assertEquals(0, read.exitValue());
            var link = folder.toPath().resolveSibling("notes-backup-abc123");
            Files.createSymbolicLink(link, folder.toPath());
            try (Guest guest = new Guest()) {
                assertThrows(DebianSetup.Problem.class,
                        () -> guest.setup.backupNotes(folder.getName(), link.getFileName().toString()));
            }
            assertTrue(Files.isSymbolicLink(link));
        } finally {
            writer.getOutputStream().close();
            if (!writer.waitFor(2, TimeUnit.SECONDS)) writer.destroyForcibly();
        }
    }

    private void checkNotebook(File directory, boolean write) throws Exception {
        ProcessBuilder check = new ProcessBuilder("/usr/bin/python3", "-ISB", "check.py", "8001").directory(directory);
        if (write) check.command().add("example");
        Process process = check.start();
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            assertTrue(new String(process.getInputStream().readAllBytes(), US_ASCII).contains("SQLite OK | recent: 1"));
        } finally { process.destroyForcibly(); }
    }
}
