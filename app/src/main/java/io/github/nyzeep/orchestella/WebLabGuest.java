package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.BooleanSupplier;

/** One launch-owned PTY. Only the fixed helper runs. The edited page travels as bytes, never shell input. */
final class WebLabGuest {
    static final int PORT = 8000;
    static final int LIMIT = 256 * 1024;
    private static final int WINDOW = 1536;

    static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    record Target(String user, String name, String entry) {
        String request() throws IOException {
            ProjectRules.INSTANCE.checkRoot(name);
            if (user == null || !user.matches("[a-z_][a-z0-9_-]{1,15}") || user.equals("root") || user.equals("nobody")
                    || entry != null && !"index.html".equals(entry) && !"public/index.html".equals(entry)) throw invalid();
            return user + " " + Base64.getEncoder().encodeToString(name.getBytes(UTF_8)) + " "
                    + (entry == null ? "-" : entry);
        }
    }

    // Neither the authorization value nor the independent response marker is put in a URL or log.
    static final class Ticket {
        private final String auth;
        private final String marker;

        Ticket(String auth, String marker) {
            this.auth = auth;
            this.marker = marker;
        }

        byte[] read(int port, byte[] expected) throws IOException {
            URL url = new URL("http://127.0.0.1:" + port + "/");
            var http = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            try {
                http.setUseCaches(false);
                http.setInstanceFollowRedirects(false);
                http.setConnectTimeout(2000);
                http.setReadTimeout(3000);
                http.setRequestProperty("Connection", "close");
                http.setRequestProperty("Accept-Encoding", "identity");
                http.setRequestProperty("Authorization", "Bearer " + auth);
                if (http.getResponseCode() != 200 || !marker.equals(http.getHeaderField("X-Web-Lab"))
                        || !"text/html; charset=utf-8".equals(http.getContentType())
                        || http.getContentLengthLong() != expected.length || expected.length > LIMIT) {
                    throw new Problem("收到的页面与本次启动不符。已拒绝预览。");
                }
                try (var stream = new DataInputStream(http.getInputStream())) {
                    byte[] received = new byte[expected.length];
                    stream.readFully(received);
                    if (!Arrays.equals(received, expected)) throw new Problem("页面内容已变化，请重新打开项目。");
                    return received;
                }
            } finally {
                http.disconnect();
            }
        }
    }

    // Sent only for the cold re-entry check. The authenticated PROBE separately
    // verifies the exact unit template. This is a snapshot, never a STOP receipt.
    private static final String RESTART_CHECK = """
            def idle_boot(user):
                import subprocess
                def run(*args):
                    result = subprocess.run(args, cwd="/", stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                            stderr=subprocess.PIPE, timeout=3, env={"PATH":"/usr/bin:/bin","LC_ALL":"C"})
                    need(result.returncode == 0 and not result.stderr, "UNVERIFIED")
                    return result.stdout
                unit = "orchestella-code-server.service"
                wanted = dict(Id=unit, LoadState="loaded", ActiveState="inactive", SubState="dead",
                              FragmentPath="/etc/systemd/system/" + unit, NeedDaemonReload="no",
                              DropInPaths="", Job="", MainPID="0", ControlPID="0", User=user, Result="success")
                try:
                    with open("/proc/sys/kernel/random/boot_id", encoding="ascii") as f:
                        boot = f.read(38)
                    need(len(boot) == 37 and boot.endswith("\\n"), "UNVERIFIED")
                    fields = run("/usr/bin/systemctl", "--system", "show", "--no-pager", "--all",
                                 "--property=" + ",".join(wanted), unit).decode("ascii").splitlines()
                    need(len(fields) == len(wanted) and set(fields) == {k+"="+v for k,v in wanted.items()}, "UNVERIFIED")
                    # Reject a local port in either family, even on a non-loopback address.
                    for table, digits, remote in (("/proc/net/tcp", 8, "rem_address"),
                                                  ("/proc/net/tcp6", 32, "remote_address")):
                        with open(table, encoding="ascii") as stream:
                            header = stream.readline(512)
                            names = ["sl", "local_address", remote, "st", "tx_queue", "rx_queue", "tr",
                                     "tm->when", "retrnsmt", "uid", "timeout", "inode"]
                            need(header.endswith("\\n") and header.split() == names, "UNVERIFIED")
                            address = re.compile(r"[0-9A-F]{%d}:[0-9A-F]{4}" % digits)
                            for line in stream:
                                row = line.split()
                                need(line.endswith("\\n") and len(row) >= 10 and re.fullmatch("[0-9]+:", row[0])
                                     and address.fullmatch(row[1]) and address.fullmatch(row[2])
                                     and re.fullmatch("[0-9A-F]{2}", row[3]) and not row[1].endswith(":1F90"), "UNVERIFIED")
                    # Bound but not yet listening sockets are absent from procfs.
                    need(not run("/usr/bin/ss", "-H", "-n", "-t", "-B", "sport = :8080"), "UNVERIFIED")
                    return boot[:-1]
                except (subprocess.SubprocessError, OSError, ValueError):
                    need(False, "UNVERIFIED")
            """;

    private static final String PROGRAM = """
            import errno, fcntl, hashlib, http.client, http.server, os, pwd, re, secrets, select, signal, socket, stat, sys, time, threading
            limit = %LIMIT%
            def reply(text):
                print("WEB:" + text)
            def need(ok, code="UNSAFE"):
                if not ok:
                    reply(code)
                    sys.exit(1)
            def safe(info):
                return info.st_uid in (0, os.geteuid()) and not info.st_mode & 0o022
            def account(name):
                need(re.fullmatch("[a-z_][a-z0-9_-]{1,15}", name) and name not in ("root","nobody"))
                flags = os.O_NOFOLLOW|os.O_RDONLY|os.O_DIRECTORY
                etc = os.open("/etc",flags)
                need(os.fstat(etc).st_uid == 0 and safe(os.fstat(etc)))
                if os.geteuid() == 0:
                    owner = os.open("orchestella",flags,dir_fd=etc)
                    need(os.fstat(owner).st_uid == 0 and safe(os.fstat(owner)))
                    fd = os.open("instance-user",os.O_NOFOLLOW|os.O_RDONLY|os.O_NONBLOCK,dir_fd=owner)
                    with os.fdopen(fd,"rb") as marker:
                        info = os.fstat(fd)
                        need(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                             and stat.S_IMODE(info.st_mode) == 0o600)
                        need(marker.read(18) in (name.encode(), name.encode()+b"\\n"))
                    os.close(owner)
                os.close(etc)
                user = pwd.getpwnam(name)
                uid, gid = user.pw_uid, user.pw_gid
                need(1000 <= uid < 65534 and 0 < gid < 65534 and user.pw_name == name
                     and user.pw_dir == "/home/" + name and user.pw_shell in ("/bin/sh","/bin/bash","/usr/bin/bash"))
                if os.geteuid() == 0:
                    os.setgroups([])
                    os.setgid(gid)
                    os.setuid(uid)
                need(os.getresuid() == (uid,uid,uid) and os.getresgid() == (gid,gid,gid) and 0 not in os.getgroups())
            def located():
                for parent, part, child in chain:
                    info = os.fstat(child)
                    if not safe(info) or not os.path.samestat(info, os.lstat(part,dir_fd=parent)):
                        return False
                return True
            def here():
                need(located(), "CHANGED")
            def read_file(fd):
                info = os.fstat(fd)
                need(stat.S_ISREG(info.st_mode) and safe(info) and info.st_uid == os.geteuid() and info.st_nlink == 1)
                with os.fdopen(os.dup(fd), "rb") as stream:
                    stream.seek(0)
                    return stream.read(limit+1)
            def digest(data):
                return hashlib.sha256(data).hexdigest()
            def upload(size):
                need(0 < size <= limit)
                body = bytearray()
                while len(body) < size:
                    reply("NEXT " + str(len(body)))
                    block = sys.stdin.buffer.read(min(size-len(body), 1536))
                    need(block)
                    body.extend(block)
                return bytes(body)
            def save(body):
                need(original.st_mode & 0o200 and os.fstat(directory).st_mode & 0o200, "READONLY")
                need(not original.st_mode & 0o7000)
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                tmp = ".web-" + secrets.token_hex(12)
                out = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=directory)
                try:
                    with os.fdopen(out, "wb") as stream:
                        stream.write(body)
                        stream.flush()
                        need(os.fstat(stream.fileno()).st_gid == original.st_gid)
                        os.fchmod(stream.fileno(), stat.S_IMODE(original.st_mode))
                        os.fsync(stream.fileno())
                        staged = os.fstat(stream.fileno())
                    need(os.path.samestat(staged, os.lstat(tmp, dir_fd=directory)))
                    need(os.path.samestat(original, os.lstat("index.html", dir_fd=directory))
                         and read_file(fd) == page, "CHANGED")
                    here()
                    os.replace(tmp, "index.html", src_dir_fd=directory, dst_dir_fd=directory)
                    tmp = None
                    os.fsync(directory)
                    check = os.open("index.html", flags, dir_fd=directory)
                    need(read_file(check) == body and os.fstat(check).st_mode == original.st_mode, "CHANGED")
                    reply("SAVED " + digest(body))
                finally:
                    if tmp:
                        os.unlink(tmp, dir_fd=directory)
            class Page(http.server.BaseHTTPRequestHandler):
                def setup(self):
                    self.request.settimeout(2)
                    super().setup()
                def log_message(self, *args):
                    pass
                def do_GET(self):
                    global last
                    if (self.path != "/" or "Origin" in self.headers or
                            self.headers.get_all("Authorization") != ["Bearer " + auth] or
                            not re.fullmatch(r"127[.]0[.]0[.]1:[0-9]{1,5}", self.headers.get("Host", ""))):
                        self.send_error(403)
                        return
                    self.send_response(200)
                    self.send_header("X-Web-Lab", marker)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Security-Policy", "sandbox; default-src 'none'; style-src 'unsafe-inline'")
                    self.send_header("Content-Length", str(len(page)))
                    self.end_headers()
                    self.wfile.write(page)
                    last = time.monotonic()
            def serve():
                global auth, marker, last
                auth, marker = secrets.token_hex(32), secrets.token_hex(16)
                with http.server.HTTPServer(("127.0.0.1", 8000), Page) as server:
                    signal.alarm(5)
                    probe = http.client.HTTPConnection("127.0.0.1", 8000, timeout=2)
                    probe.request("GET", "/", headers={"Authorization": "Bearer " + auth})
                    # A page can exceed the loopback send buffer. Drain both
                    # ends of the initial content check concurrently.
                    handler = threading.Thread(target=server.handle_request,daemon=True)
                    handler.start()
                    response = probe.getresponse()
                    need(response.status == 200 and response.getheader("X-Web-Lab") == marker and response.read() == page)
                    probe.close()
                    handler.join()
                    signal.alarm(0)
                    reply("READY " + auth + " " + marker)
                    last = time.monotonic()
                    checked = False
                    while time.monotonic() - last < 25:
                        ready = select.select([server, sys.stdin], [], [], 1)[0]
                        if sys.stdin in ready:
                            # An interrupted VERIFY may be followed immediately by STOP.
                            # Do not buffer the second command behind select().
                            command = sys.stdin.buffer.raw.readline(8)
                            if command == b"STOP\\n":
                                break
                            need(command == b"VERIFY\\n" and not checked)
                            checked = True
                            try:
                                valid = (located() and os.path.samestat(original, os.lstat("index.html", dir_fd=directory))
                                         and read_file(fd) == page)
                            except OSError:
                                valid = False
                            reply("VERIFIED " + marker if valid else "STALE")
                            if valid:
                                last = time.monotonic()
                        if server in ready:
                            signal.alarm(5)
                            server.handle_request()
                            signal.alarm(0)
                reply("STOPPED")
            try:
                reply("REQUEST " + str(os.getpid()))
                request = sys.stdin.buffer.readline(640).decode("ascii").split()
                action, name = request[:2]
                if action == "CHECK":
                    # The original single-process helper must be gone, even if START was
                    # delayed and it had not bound the port when its owner disconnected.
                    need(name.isdecimal() and 1 < int(name) <= 4194304)
                    try:
                        os.kill(int(name), 0)
                    except ProcessLookupError:
                        with socket.socket() as probe:
                            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                            probe.bind(("127.0.0.1", 8000))
                            probe.listen(1)
                        reply("EXITED " + name)
                        sys.exit(0)
                    need(False, "PENDING")
                action, user, encoded, entry, expected, size, checksum = request
                account(user)
                raw = base64.b64decode(encoded,validate=True)
                name = raw.decode("utf-8")
                need(0 < len(raw) <= 255 and name[0].isalnum() and not name.endswith(".")
                     and ".." not in name and not re.search(r"[\\x00-\\x1f/\\\\]", name))
                access = action in ("ACCESS","RESTART_CHECK")
                need(entry in ("index.html","public/index.html") or entry == "-" and access)
                directory, chain = None, []
                parts = [sys.argv[1], "oe-projects", name]
                if entry == "public/index.html":
                    parts.append("public")
                for pos, part in enumerate(parts):
                    child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
                    info = os.fstat(child)
                    need(safe(info))
                    need(pos or info.st_uid == 0)
                    if pos:
                        need(info.st_uid == os.geteuid() and info.st_dev == os.fstat(directory).st_dev)
                    if pos == 1:
                        need(info.st_gid == os.getegid() and stat.S_IMODE(info.st_mode) == 0o700)
                    if pos >= 2 and access:
                        need(info.st_mode & 0o700 == 0o700, "READONLY")
                    chain.append((directory,part,child))
                    directory = child
                here()
                flags = os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW
                if access:
                    boot = idle_boot(user) if action == "RESTART_CHECK" else None
                    if entry != "-":
                        check = os.open("index.html", flags, dir_fd=directory)
                        info = os.fstat(check)
                        need(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and safe(info)
                             and info.st_uid == os.geteuid() and info.st_dev == os.fstat(directory).st_dev)
                        need(info.st_mode & 0o600 == 0o600, "READONLY")
                    here()
                    identity = [(os.fstat(child).st_dev,os.fstat(child).st_ino) for _,_,child in chain]
                    key = digest(repr((os.geteuid(),identity)).encode())
                    reply("ACCESS " + key if boot is None else "RESTART " + key + " " + boot)
                    sys.exit(0)
                fd = os.open("index.html", flags, dir_fd=directory)
                original = os.fstat(fd)
                need(original.st_dev == os.fstat(directory).st_dev)
                page = read_file(fd)
                need(0 < len(page) <= limit and digest(page) == expected, "CHANGED")
                here()
                if action == "SAVE":
                    data = upload(int(size))
                    need(digest(data) == checksum)
                    save(data)
                else:
                    need(action == "START" and size == "0")
                    serve()
            except OSError as error:
                reply("BUSY" if error.errno == errno.EADDRINUSE else "UNSAFE")
                sys.exit(1)
            except (KeyError,ValueError):
                reply("UNSAFE")
                sys.exit(1)
            """.replace("%LIMIT%", Integer.toString(LIMIT));

    private static final String PREPARE = "exec /bin/sh -c 'PATH=/usr/bin:/bin; export PATH; "
            + "stty -echo -echonl raw -iexten -ixoff min 1 time 0 || exit 1; "
            + "exec /usr/bin/env -i PATH=/usr/bin:/bin LC_ALL=C /usr/bin/python3 -ISBu -c \"$1\" /mnt 2>/dev/null' sh '"
            + "import base64,hashlib,sys; print(\"\\nWEB:\"+\"BOOT\"); n=%LENGTH%; "
            + "part=lambda p: (print(\"WEB:PART \"+str(p)) if p else None) or sys.stdin.buffer.read(min(n-p,1536)); "
            + "code=base64.b64decode(b\"\".join(part(p) for p in range(0,n,1536)),validate=True); "
            + "hashlib.sha256(code).hexdigest()==\"%SUM%\" or sys.exit(1); exec(code)'\r";

    private final InputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    // Set before writing START. EOF and a local PTY close are not stop receipts.
    private int pendingPid;
    private Ticket started;
    private String pendingProof;

    WebLabGuest(InputStream input, OutputStream output, BooleanSupplier current) {
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.current = current;
    }

    static boolean valid(String name) { return name != null && name.matches("web-lab-[0-9a-f]{6}"); }

    String authorize(Target target) throws IOException {
        String request = target.request();
        begin();
        send(("ACCESS " + request + " - 0 -\n").getBytes(US_ASCII));
        String result = reply();
        if (!result.matches("ACCESS [0-9a-f]{64}")) throw invalid();
        return result.substring(7);
    }

    record RestartEvidence(String directory, String bootId) {}

    RestartEvidence restartEvidence(Target target) throws IOException {
        String request = target.request();
        begin(RESTART_CHECK + PROGRAM);
        send(("RESTART_CHECK " + request + " - 0 -\n").getBytes(US_ASCII));
        String result = reply();
        if (!current.getAsBoolean() || Thread.currentThread().isInterrupted() ||
                !result.matches("RESTART [0-9a-f]{64} [0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}") ||
                result.endsWith(" 00000000-0000-0000-0000-000000000000")) {
            throw new Problem("未能确认实例已重启且服务和端口空闲，请检查服务状态。");
        }
        String[] fields = result.split(" ");
        return new RestartEvidence(fields[1], fields[2]);
    }

    Ticket start(Target target, byte[] expected) throws IOException {
        String request = validate(target, expected);
        pendingPid = begin();
        send(("START " + request + " " + digest(expected) + " 0 -\n").getBytes(US_ASCII));
        String receipt = reply(true);
        if (!ready(receipt) || !current.getAsBoolean() || Thread.currentThread().isInterrupted()) throw invalid();
        String[] fields = receipt.split(" ");
        started = new Ticket(fields[1], fields[2]);
        return started;
    }

    // The user may have spent time deciding. Ask the exact helper on its private PTY
    // to recheck its pinned file before allocating a phone listener. Never replay VERIFY.
    void confirm(Ticket ticket) throws IOException {
        if (ticket == null || ticket != started || pendingPid == 0) throw invalid();
        started = null;
        String expected = "VERIFIED " + ticket.marker;
        pendingProof = expected;
        send("VERIFY\n".getBytes(US_ASCII));
        String receipt = reply();
        pendingProof = null;
        if ("STALE".equals(receipt)) throw new Problem("网页已变化，请重新打开项目。");
        if (!expected.equals(receipt) || !current.getAsBoolean() || Thread.currentThread().isInterrupted()) throw invalid();
    }

    void save(Target target, byte[] expected, byte[] next) throws IOException {
        checkPage(next);
        String request = validate(target, expected);
        begin();
        String sum = digest(next);
        send(("SAVE " + request + " " + digest(expected) + " " + next.length + " " + sum + "\n").getBytes(US_ASCII));
        sendParts(next, "NEXT ", true);
        expect("SAVED " + sum);
    }

    void stop() throws IOException {
        if (pendingPid == 0) return;
        output.write("STOP\n".getBytes(US_ASCII));
        output.flush();
        String result = reply();
        // Cancelling the wait can leave one matching reply in the PTY ahead of STOPPED.
        if (pendingProof != null) {
            if (pendingProof.equals(result) || "STALE".equals(result)) result = reply();
        } else if (ready(result)) result = reply();
        if (!result.equals("STOPPED")) throw invalid();
        pendingPid = 0;
        pendingProof = null;
        started = null;
    }

    int pendingPid() { return pendingPid; }

    void verifyStopped(int pid) throws IOException {
        if (pid < 2 || pid > 4194304) throw invalid();
        begin();
        send(("CHECK " + pid + " - 0 -\n").getBytes(US_ASCII));
        expect("EXITED " + pid);
    }

    private static boolean ready(String receipt) {
        return receipt.matches("READY [a-f0-9]{64} [a-f0-9]{32}");
    }

    private static String validate(Target target, byte[] expected) throws IOException {
        if (target.entry() == null) throw new Problem("没有指定静态网页入口。");
        checkPage(expected);
        return target.request();
    }

    private int begin() throws IOException {
        return begin(PROGRAM);
    }

    private int begin(String program) throws IOException {
        byte[] code = program.getBytes(US_ASCII);
        byte[] body = Base64.getEncoder().encode(code);
        send(PREPARE.replace("%SUM%", digest(code)).replace("%LENGTH%", Integer.toString(body.length)).getBytes(US_ASCII));
        int remaining = 16384;
        while (true) {
            String line = line(Math.min(4096, remaining));
            if (line.equals("WEB:BOOT")) break;
            remaining -= line.length() + 1;
        }
        sendParts(body, "PART ", false);
        String request = reply();
        if (!request.matches("REQUEST [1-9][0-9]{0,6}")) throw invalid();
        int pid = Integer.parseInt(request.substring(8));
        if (pid <= 1 || pid > 4194304) throw invalid();
        return pid;
    }

    static void checkPage(byte[] page) throws Problem {
        if (page.length == 0 || page.length > LIMIT || !Arrays.equals(page, new String(page, UTF_8).getBytes(UTF_8))) {
            throw new Problem("请使用非空的 UTF-8 网页，大小不超过 256 KiB。");
        }
        for (byte value : page) if (value == 0) throw new Problem("网页含无效字符。");
    }

    private void sendParts(byte[] bytes, String prefix, boolean first) throws IOException {
        for (int pos = 0; pos < bytes.length; pos += WINDOW) {
            if (first || pos != 0) expect(prefix + pos);
            send(Arrays.copyOfRange(bytes, pos, Math.min(pos + WINDOW, bytes.length)));
        }
    }

    private void send(byte[] bytes) throws IOException {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) throw invalid();
        output.write(bytes);
        output.flush();
    }

    private String line(int limit) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            int b = input.read();
            if (b < 0) break;
            if (b == '\n') return line.toString();
            if (b != '\r') line.append((char) b);
        }
        throw invalid();
    }

    private String reply() throws IOException { return reply(false); }

    private String reply(boolean awaitingStart) throws IOException {
        String line = line(160);
        if (!line.startsWith("WEB:")) throw invalid();
        return switch (line.substring(4)) {
            case "PENDING" -> throw new Problem("上一次预览尚未确认停止。请稍后再试或正常关闭实例。");
            case "BUSY", "CHANGED" -> {
                // Only a refusal of START precedes serving any page.
                if (awaitingStart) pendingPid = 0;
                throw new Problem(line.equals("WEB:BUSY") ? "实例内的 8000 端口已占用。请先停止原服务。"
                        : "网页已更改，请重新读取后再操作。");
            }
            case "READONLY" -> throw new Problem("当前网页或目录只读，不能保存。");
            case "UNSAFE" -> throw new Problem("请核对网页目录、文件权限和软链接。");
            default -> line.substring(4);
        };
    }

    private void expect(String expected) throws IOException {
        if (!reply().equals(expected)) throw invalid();
    }

    private static Problem invalid() { return new Problem("网页操作未确认。请重新检查实例和项目文件。"); }

    private static String digest(byte[] data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(Integer.toHexString(0x100 | (b & 255)).substring(1));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
