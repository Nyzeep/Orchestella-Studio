package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.junit.Test;

public class WebLabGuestTest {
    private static final String BOOT = "0dd568df-3082-4cef-8b30-5f5f76b8425b";
    private static final String DIRECTORY = "c".repeat(64);
    private static final WebLabGuest.Target TARGET = new WebLabGuest.Target("developer", "中文项目", null);

    /** Model the fixed PTY transport, including the final launch ownership check. */
    private static WebLabGuest.RestartEvidence response(String reply, boolean keepOwner) throws IOException {
        return response(reply, keepOwner, new ByteArrayOutputStream());
    }

    private static WebLabGuest.RestartEvidence response(String reply, boolean keepOwner,
            ByteArrayOutputStream script) throws IOException {
        var active = new AtomicBoolean(true);
        try (var input = new PipedInputStream(); var peer = new PipedOutputStream(input)) {
            var protocol = new OutputStream() {
                int remaining = -1;
                int sent;
                @Override public void write(int b) { throw new AssertionError(); }

                @Override public void write(byte[] packet) throws IOException {
                    var line = new String(packet, US_ASCII);
                    if (remaining < 0) {
                        var size = Pattern.compile(" n=([0-9]+);").matcher(line);
                        assertTrue(size.find());
                        remaining = Integer.parseInt(size.group(1));
                        peer.write("WEB:BOOT\n".getBytes(US_ASCII));
                    } else if (remaining > 0) {
                        script.write(packet);
                        remaining -= packet.length;
                        sent += packet.length;
                        assertTrue(remaining >= 0);
                        String ack = remaining == 0 ? "REQUEST 21" : "PART " + sent;
                        peer.write(("WEB:" + ack + "\n").getBytes(US_ASCII));
                    } else {
                        assertEquals("RESTART_CHECK " + TARGET.request() + " - 0 -\n", line);
                        active.set(keepOwner);
                        peer.write(("WEB:" + reply + "\n").getBytes(US_ASCII));
                    }
                }
            };
            return new WebLabGuest(input, protocol, active::get).restartEvidence(TARGET);
        }
    }

    @Test public void onlyACompleteLiveReceiptCanAuthorizeAnOffer() throws IOException {
        String valid = "RESTART " + DIRECTORY + " " + BOOT;
        var proof = response(valid, true);
        assertEquals(DIRECTORY, proof.directory());
        assertEquals(BOOT, proof.bootId());
        assertThrows(IOException.class, () -> response(valid, false));
        for (String wrong : new String[]{"ACCESS " + DIRECTORY, "RESTART " + DIRECTORY,
                "RESTART none " + BOOT, "RESTART " + DIRECTORY + " 00000000-0000-0000-0000-000000000000",
                valid + " duplicate", valid.toUpperCase(java.util.Locale.ROOT), "UNSAFE", "UNVERIFIED"}) {
            assertThrows(IOException.class, () -> response(wrong, true));
        }
    }

    @Test(timeout = 15000) public void transmittedGuestCheckRequiresAnIdleUnitAndVacantTcpPort() throws Exception {
        assumeTrue("Needs the POSIX guest interpreter", new File("/usr/bin/python3").canExecute());
        var script = new ByteArrayOutputStream();
        response("RESTART " + DIRECTORY + " " + BOOT, true, script);
        // Execute only the check actually shipped over the PTY. All file reads and command results
        // are synthetic, including the ordinary-account systemd 257 empty Job and DropInPaths fields.
        var fixture = """
                import ast, base64, io, re, subprocess, sys
                source = ast.parse(base64.b64decode(sys.stdin.buffer.read(), validate=True))
                check, = [n for n in source.body if isinstance(n, ast.FunctionDef) and n.name == "idle_boot"]
                class Refused(Exception): pass
                def need(ok, reason):
                    if not ok: raise Refused(reason)
                def fake_open(name, **options):
                    if name == "/proc/sys/kernel/random/boot_id":
                        return io.StringIO("bad\\n" if case == "boot" else boot + "\\n")
                    assert name in ("/proc/net/tcp", "/proc/net/tcp6")
                    v6 = name.endswith("6")
                    if v6 and case == "unreadable": raise OSError()
                    if not v6 and case == "header": return io.StringIO("sl local_address rem_address st\\n")
                    remote = "remote_address" if v6 else "rem_address"
                    text = "sl local_address " + remote + " st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\\n"
                    host = "0" * (32 if v6 else 8)
                    local = "1F90" if case == ("busy6" if v6 else "busy4") else "4444"
                    peer = "1F90" if case == "remote" else "0000"
                    return io.StringIO(f"{text}0: {host}:{local} {host}:{peer} 0A 0 0 0 0 0 0\\n")
                def run(args, **options):
                    assert options["stdin"] == subprocess.DEVNULL and 0 < options["timeout"] <= 3
                    assert not options.get("shell")
                    if args[0] == "/usr/bin/ss":
                        assert args[1:] == ("-H", "-n", "-t", "-B", "sport = :8080")
                        calls.append("ss")
                        return subprocess.CompletedProcess(args, int(case == "ss_error"), b"busy" if case == "bound" else b"", b"")
                    unit = "orchestella-code-server.service"
                    fields = dict(Id=unit, LoadState="loaded", ActiveState="inactive", SubState="dead",
                                  FragmentPath="/etc/systemd/system/" + unit, NeedDaemonReload="no",
                                  DropInPaths="", Job="", MainPID="0", ControlPID="0", User="developer", Result="success")
                    assert args == ("/usr/bin/systemctl", "--system", "show", "--no-pager", "--all",
                                    "--property=" + ",".join(fields), unit)
                    calls.append("unit")
                    if case == "timeout": raise subprocess.TimeoutExpired(args, 3)
                    if case == "missing": del fields["Job"]
                    if case in fields: fields[case] = "changed"
                    text = "".join(k + "=" + v + "\\n" for k, v in fields.items())
                    if case == "duplicate": text += "Job=\\n"
                    return subprocess.CompletedProcess(args, int(case == "error"), text.encode(), b"warn" if case == "warning" else b"")
                def forbid(event, args):
                    if event in ("subprocess.Popen", "socket.connect", "os.system"): raise AssertionError(event)
                sys.addaudithook(forbid)
                subprocess.run = run
                boot = sys.argv[1]
                env = dict(open=fake_open, need=need, re=re)
                exec(compile(ast.Module([check], []), "<guest>", "exec"), env)
                for case in ("idle", "remote", "busy4", "busy6", "unreadable", "header", "boot", "bound",
                             "ss_error", "error", "timeout", "warning", "missing", "duplicate", "Job", "User",
                             "ActiveState", "SubState", "MainPID", "ControlPID", "DropInPaths", "NeedDaemonReload",
                             "Result", "LoadState", "Id", "FragmentPath"):
                    calls = []
                    try:
                        actual = env["idle_boot"]("developer")
                    except Refused:
                        assert case not in ("idle", "remote"), case
                    else:
                        assert case in ("idle", "remote") and actual == boot and calls == ["unit", "ss"], case
                print("OK")
                """;
        var command = new ProcessBuilder("/usr/bin/python3", "-ISB", "-c", fixture, BOOT).redirectErrorStream(true);
        command.environment().clear();
        var child = command.start();
        try {
            try (var stdin = child.getOutputStream()) { script.writeTo(stdin); }
            assertTrue("guest fixture timed out", child.waitFor(8, TimeUnit.SECONDS));
            String output = new String(child.getInputStream().readAllBytes(), US_ASCII);
            assertEquals(output, 0, child.exitValue());
            assertEquals("OK", output.trim());
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }
}
