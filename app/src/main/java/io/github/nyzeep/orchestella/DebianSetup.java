package io.github.nyzeep.orchestella;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One operation on a fresh, launch-bound private PTY. No guest text is displayed or replayed. */
final class DebianSetup {
    enum Profile {
        DEVELOPMENT(List.of("git", "python3", "python3-venv", "nano"), """
                probe git --version
                probe python3 -ISB -c 'import sys; sys.exit(sys.version_info.major != 3)'
                probe python3 -ISB -c 'import venv,ensurepip; ensurepip.version()'
                editor() { nano --version || vim --version || vi --version; }
                probe editor
                """),
        WEB(List.of("python3"), """
                probe /usr/bin/python3 -ISB -c 'import http.server,hashlib,secrets,select,fcntl'
                """),
        SERVER(List.of("python3", "curl", "iproute2"), """
                probe python3 -ISB -c 'import http.server,sqlite3; sqlite3.connect(":memory:").execute("SELECT 1")'
                probe curl --version
                probe ss -V
                """);

        final List<String> packages;
        final String probes;

        Profile(List<String> packages, String probes) {
            this.packages = packages;
            this.probes = probes;
        }
    }

    enum Api { UP, CLOSED, OTHER, UNKNOWN }

    enum UnitState {
        ACTIVE, INACTIVE, FAILED, STARTING, UNKNOWN;

        static UnitState decode(char code) {
            return switch (code) {
                case 'A' -> ACTIVE;
                case 'I' -> INACTIVE;
                case 'F' -> FAILED;
                case 'S' -> STARTING;
                default -> UNKNOWN;
            };
        }
    }

    private record Session(boolean admin, long freeMiB) {
        void requireAdmin() throws Problem {
            if (!admin) throw new Problem(ADMIN_REQUIRED);
        }
    }

    private record Tools(List<String> missing, List<String> unknown) {}

    static final class Report {
        final Profile profile;
        final boolean admin;
        final long freeMiB;
        final List<String> missing;
        final List<String> unknown;
        final long downloadBytes;
        final Api api;
        final UnitState docker;
        final UnitState ssh;
        final UnitState sshSocket;
        private final String notesRun;

        private Report(Profile profile, Session session, Tools tools, long downloadBytes, String services) {
            this.profile = profile;
            this.admin = session.admin();
            this.freeMiB = session.freeMiB();
            this.missing = List.copyOf(tools.missing());
            this.unknown = List.copyOf(tools.unknown());
            this.downloadBytes = downloadBytes;
            String[] fields = services.split(" ");
            api = Api.valueOf(fields[1]);
            docker = UnitState.decode(fields[2].charAt(0));
            ssh = UnitState.decode(fields[2].charAt(1));
            sshSocket = UnitState.decode(fields[2].charAt(2));
            notesRun = fields.length == 4 ? fields[3] : null;
        }

        // Correlate the HTTP response with the current launch. This public marker
        // never authorizes a stop. Only the original private PTY can do that.
        boolean serving(String run) {
            return api == Api.UP && run != null && run.equals(notesRun);
        }

        boolean canInstall() {
            return admin && !missing.isEmpty();
        }

        boolean projectVerified() {
            return admin && profile == Profile.DEVELOPMENT && missing.isEmpty() && unknown.isEmpty();
        }

        boolean canStartNotes() {
            return admin && profile == Profile.SERVER && api == Api.CLOSED
                    && !missing.contains("python3") && !unknown.contains("python3");
        }
    }

    static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    private static final String INVALID = "未收到有效回执。请检查独立终端和实例状态，再重新检测。";
    private static final String ADMIN_REQUIRED = "当前独立终端仅可只读检查。安装工具和管理便签需要实例管理员权限。";
    private static final String PREPARE = "exec /bin/sh -c 'PATH=/usr/bin:/bin; export PATH; "
            + "stty -echo -echonl icanon icrnl || exit 1; printf \"\\n%s%s\\n\" OE_ENV: READY; "
            + "exec /usr/bin/env -i PATH=/usr/sbin:/usr/bin:/sbin:/bin LC_ALL=C HOME=/ "
            + "DEBIAN_FRONTEND=noninteractive /bin/sh -s 2>/dev/null'\r";
    private static final String PRECHECK = """
            reply() { printf 'OE_ENV:%s\\n' "$1"; }
            fail() { reply "$1"; exit 1; }
            uid=$(id -u) || fail PTY_USER
            case "$uid" in
                0) role=ADMIN; export HOME=/root;;
                ''|*[!0-9]*|0?*) fail PTY_USER;;
                *) [ "${#uid}" -le 10 ] || fail PTY_USER; role=USER;;
            esac
            cd / || fail BASE_ERROR
            """;
    private static final String BASE = """
            state=/var/lib/orchestella/provision/state
            grep -Fxq runtime=uml "$state" && grep -Fxq status=ready "$state" &&
              grep -Fxq systemd /proc/1/comm && [ ! -e /run/orchestella-provision.lock ] || fail BASE_ERROR
            probe() {
                "$@" </dev/null >/dev/null 2>&1
                case $? in
                    0) bits=${bits}1;;
                    127) bits=${bits}0;;
                    126) bits=${bits}U;;
                    *) if [ "$role" = ADMIN ]; then bits=${bits}0; else bits=${bits}U; fi;;
                esac
            }
            reply "BASE $role $(df -Pm / | awk 'NR==2 {print $4}')"
            """;
    // Exercise a real interpreter in a throwaway venv. No project files, Git hooks or pip downloads.
    private static final String DEV_CHECK = """
            python3 -ISB -c '
            import os, signal, subprocess, tempfile, venv
            signal.signal(signal.SIGHUP, signal.default_int_handler)
            with tempfile.TemporaryDirectory(prefix="oe-check-", dir="/tmp") as root:
                os.environ.update(HOME=root, GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null")
                subprocess.run(["git", "init", "--quiet", "--template=", root], check=True, timeout=10)
                venv.EnvBuilder(symlinks=True, with_pip=False).create(root + "/env")
                subprocess.run([root + "/env/bin/python", "-IB", "-c",
                                "import sys; sys.exit(sys.prefix == sys.base_prefix)"], check=True, timeout=10)
            ' </dev/null >/dev/null || fail PROJECT_ERROR
            reply VERIFIED
            """;
    // No proxy, redirects, socket activation of Docker, LAN leases, or user notebook content.
    private static final String NOTES_HEALTH = """
            api=UNKNOWN
            marker=
            if [ -x /usr/bin/python3 ]; then
                result=$(timeout 5 python3 -ISB -c '
            import http.client, json, re, sys
            conn = http.client.HTTPConnection("127.0.0.1", 8001, timeout=2)
            try:
                conn.connect()
            except ConnectionRefusedError:
                sys.exit(2)
            conn.request("GET", "/health")
            r = conn.getresponse()
            body = r.read(129)
            if r.status != 200 or len(body) > 128 or json.loads(body) != {"status":"ok"}:
                sys.exit(1)
            tag = re.fullmatch("oe-notes/([a-f0-9]{32})", r.getheader("Server", ""))
            if tag:
                print(" " + tag[1])
            ' </dev/null)
                case $? in 0) api=UP; marker=$result;; 2) api=CLOSED;; *) api=OTHER;; esac
            fi
            """;
    private static final String UNITS = """
            bits=
            for unit in docker.service ssh.service ssh.socket; do
                status=$(timeout 4 systemctl is-active "$unit" </dev/null)
                case "$?:$status" in
                    0:active) bits=${bits}A;;
                    3:inactive) bits=${bits}I;;
                    3:failed) bits=${bits}F;;
                    3:activating) bits=${bits}S;;
                    *) bits=${bits}U;;
                esac
            done
            reply "SERVICES $api $bits$marker"
            """;
    private static final String CHECK_APT = """
            [ "$(id -u)" = 0 ] && command -v apt-get >/dev/null || fail AUTH
            for src in /etc/apt/sources.list /etc/apt/sources.list.d/*.list /etc/apt/sources.list.d/*.sources; do
                [ -f "$src" ] || continue
                [ ! -L "$src" ] && [ -r "$src" ] || fail TRUST
                grep -Eiq '(trusted|allow-insecure|allow-weak|allow-downgrade-to-insecure)[[:space:]]*[:=][[:space:]]*(yes|true|1|on)' "$src"
                [ "$?" = 1 ] || fail TRUST
            done
            apt_step() {
                error=$1; shift
                (
                    trap '' HUP
                    exec apt-get -o DPkg::Lock::Timeout=30 -o DPkg::Use-Pty=0 -o Acquire::Retries=1 \\
                        -o Acquire::http::Timeout=20 -o Acquire::https::Timeout=20 \\
                        -o Acquire::AllowInsecureRepositories=false -o Acquire::AllowWeakRepositories=false \\
                        -o Acquire::AllowDowngradeToInsecureRepositories=false -o APT::Get::AllowUnauthenticated=false \\
                        -o APT::Update::Error-Mode=any "$@"
                ) </dev/null >/dev/null 2>&1 || fail "$error"
            }
            reply SAFE
            """;

    private final InputStream input;
    private final OutputStream output;
    private final BooleanSupplier current;
    private final ServerWorkspacePolicy release;

    DebianSetup(InputStream input, OutputStream output, BooleanSupplier current, ServerWorkspacePolicy release) {
        this.input = new BufferedInputStream(input);
        this.output = output;
        this.current = current;
        this.release = release;
    }

    private Session begin() throws IOException {
        send(PREPARE);
        int remaining = 16384;
        while (true) {
            String banner = line(Math.min(4096, remaining));
            if ("OE_ENV:READY".equals(banner)) break;
            remaining -= banner.length() + 1;
        }
        String base = PRECHECK + release.guestCheck() + BASE;
        String[] fields = request(base, "BASE (ADMIN|USER) [0-9]{1,12}").split(" ");
        return new Session(fields[1].equals("ADMIN"), Long.parseLong(fields[2]));
    }

    Report inspect(Profile profile) throws IOException {
        return report(profile, begin(), detect(profile));
    }

    private Report report(Profile profile, Session session, Tools tools) throws IOException {
        if (session.admin() && profile == Profile.DEVELOPMENT && tools.missing().isEmpty()
                && tools.unknown().isEmpty()) request(DEV_CHECK, "VERIFIED");
        String services = "SERVICES UNKNOWN UUU";
        if (profile == Profile.SERVER) {
            // A read-only inspection must not connect to an unknown HTTP listener.
            services = session.admin()
                    ? request(NOTES_HEALTH + UNITS, "SERVICES (UP|CLOSED|OTHER|UNKNOWN) [AIFSU]{3}( [a-f0-9]{32})?")
                    : request("api=UNKNOWN\nmarker=\n" + UNITS, "SERVICES UNKNOWN [AIFSU]{3}");
        }
        long bytes = !session.admin() ? -1 : tools.missing().isEmpty() ? 0 : estimate(tools.missing());
        return new Report(profile, session, tools, bytes, services);
    }

    /** Explicit second action only. A changed guest cannot expand the approved package list. */
    Report install(Report approved) throws IOException {
        if (!approved.canInstall()) throw new Problem(ADMIN_REQUIRED);
        Session session = begin();
        session.requireAdmin();
        Report now = report(approved.profile, session, detect(approved.profile));
        if (now.missing.isEmpty()) return now;
        if (!approved.missing.containsAll(now.missing)) {
            throw new Problem("所需工具已变化。请重新检测并核对安装清单。");
        }
        request(CHECK_APT, "SAFE");
        boolean cached = now.downloadBytes == 0;
        if (!cached) request("apt_step INDEX update\nreply UPDATED\n", "UPDATED");
        request("apt_step INSTALL " + (cached ? "--no-download " : "")
                + "--yes --no-remove --no-install-recommends install " + String.join(" ", now.missing)
                + "\nreply INSTALLED\n", "INSTALLED");
        Tools tools = detect(now.profile);
        if (!tools.missing().isEmpty()) {
            throw new Problem("安装后仍无法使用 " + String.join("、", tools.missing()) + "。请检查软件包和剩余空间后重试。");
        }
        return report(now.profile, session, tools);
    }

    private Tools detect(Profile profile) throws IOException {
        String tools = request("bits=\n" + profile.probes + "reply \"TOOLS $bits\"\n",
                "TOOLS [01U]{" + profile.packages.size() + "}").substring(6);
        List<String> absent = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (int i = 0; i < tools.length(); i++) {
            if (tools.charAt(i) == '0') absent.add(profile.packages.get(i));
            if (tools.charAt(i) == 'U') unknown.add(profile.packages.get(i));
        }
        return new Tools(absent, unknown);
    }

    private long estimate(List<String> missing) throws IOException {
        // Count bytes in APT's local plan. URI, mirror and credential data stay in the guest.
        String plan = request("set -- " + String.join(" ", missing) + "\n" + """
                size=unknown
                if plan=$(apt-get --print-uris --download-only --no-remove --no-install-recommends install "$@" </dev/null); then
                    size=$(printf '%s\\n' "$plan" | awk '/^\\047/ {n+=$3} END {printf "%.0f", n+0}')
                fi
                unset plan
                reply "PLAN $size"
                """, "PLAN (unknown|[0-9]{1,12})").substring(5);
        return plan.equals("unknown") ? -1 : Long.parseLong(plan);
    }

    // Pin the directory and execute the exact bytes we verified. Never run a project's
    // run.sh, imports, or a path substituted between verification and the Python launch.
    private static final String NOTES = """
            umask 077
            exec /usr/bin/python3 -ISBu -c '
            import base64, errno, hashlib, http.server, os, signal, stat, sys
            def safe(s):
                return s.st_uid == os.geteuid() and not s.st_mode & 0o022
            def regular(s):
                return safe(s) and stat.S_ISREG(s.st_mode) and s.st_nlink == 1
            def require(ok):
                if not ok:
                    print("OE_ENV:UNSAFE")
                    sys.exit(1)
            def opened(path, flags):
                try:
                    return os.open(path, flags | os.O_NOFOLLOW)
                except FileNotFoundError:
                    print("OE_ENV:MISSING")
                    sys.exit(1)
                except OSError:
                    require(False)
            for part in ("/mnt", "exchange", sys.argv[1]):
                fd = opened(part, os.O_DIRECTORY)
                require(safe(os.fstat(fd)))
                os.fchdir(fd)
                os.close(fd)
            for suffix in ("", "-journal", "-wal", "-shm"):
                path = "notes.sqlite3" + suffix
                if os.path.lexists(path):
                    require(regular(os.lstat(path)))
            fd = opened("server.py", os.O_RDONLY | os.O_NONBLOCK)
            require(regular(os.fstat(fd)))
            with os.fdopen(fd, "rb") as f:
                source = f.read(65537)
            require(base64.b64encode(hashlib.sha256(source).digest()).decode() == sys.argv[2])
            if sys.argv[4] == "resume":
                import sqlite3
                try:
                    saved = sqlite3.connect("file:notes.sqlite3?mode=rw", uri=True)
                    saved.execute("SELECT id, body FROM notes LIMIT 1")
                except sqlite3.Error:
                    print("OE_ENV:DATABASE")
                    sys.exit(1)
                sqlite3.connect = lambda path: saved
            http.server.BaseHTTPRequestHandler.version_string = lambda self, tag=sys.argv[3]: "oe-notes/" + tag
            sys.argv = ["server.py"]
            http.server.BaseHTTPRequestHandler.log_message = lambda *args: None
            signal.signal(signal.SIGHUP, signal.default_int_handler)
            try:
                exec(compile(source, "server.py", "exec"))
            except OSError as e:
                if e.errno == errno.EADDRINUSE:
                    print("OE_ENV:BUSY")
                raise
            print("OE_ENV:STOPPED")
            ' \s""";

    static boolean isNotesProject(String name) {
        return name != null && name.matches("notes-api-[0-9a-f]{6}");
    }

    String startNotes(String name, byte[] original) throws IOException {
        return startNotes(name, original, false);
    }

    // A resume hands the verified template the same open SQLite connection it checked.
    // mode=rw prohibits creating a fresh database when a moved project is selected.
    String startNotes(String name, byte[] original, boolean resume) throws IOException {
        if (!isNotesProject(name)) throw new Problem("请重新选择便签模板目录。");
        begin().requireAdmin();
        String run = UUID.randomUUID().toString().replace("-", "");
        try {
            String digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(original));
            send(NOTES + name + " " + digest + " " + run + (resume ? " resume\n" : " start\n"));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        String status;
        try {
            status = line(128);
        } catch (Problem noReceipt) {
            status = "";
        }
        checkCurrent();
        if ("OE_ENV:BUSY".equals(status)) throw new Problem("实例内 127.0.0.1:8001 已被占用。请在原终端确认服务，释放端口后再试。");
        if ("OE_ENV:MISSING".equals(status)) throw new Problem("找不到便签项目或 server.py。请核对原目录，或选择其他项目。");
        if ("OE_ENV:DATABASE".equals(status)) throw new Problem("无法读取原便签数据库。请检查 notes.sqlite3 和备份，未新建数据库。");
        if ("OE_ENV:UNSAFE".equals(status)) throw new Problem("源码已修改或目录不安全。请检查项目后手动运行，或新建便签模板。");
        if (!"Ready on http://127.0.0.1:8001/health  (Ctrl+C to stop)".equals(status)) {
            throw new Problem("未能确认启动。请先检测本机服务器，检查 Python、项目目录和实例端口 8001。");
        }
        return run;
    }

    void stopNotes() throws IOException {
        request("\003", "STOPPED");
    }

    // Copy a live database via SQLite, including committed WAL pages. Publish
    // only after verification, in a fresh private directory. No row contents
    // or guest paths are returned to the Android process.
    private static final String BACKUP = """
            umask 077
            timeout 20 /usr/bin/python3 -ISB -c '
            import os, sqlite3, stat, sys
            def check(ok):
                if not ok:
                    sys.exit(1)
            def safe(s):
                check(s.st_uid == os.geteuid() and not s.st_mode & 0o022)
            def enter(part):
                fd = os.open(part, os.O_DIRECTORY | os.O_NOFOLLOW)
                safe(os.fstat(fd))
                os.fchdir(fd)
                os.close(fd)
            enter("/mnt")
            enter("exchange")
            root = os.open(".", os.O_DIRECTORY)
            enter(sys.argv[1])
            for suffix in ("", "-journal", "-wal", "-shm"):
                name = "notes.sqlite3" + suffix
                if not suffix or os.path.lexists(name):
                    s = os.lstat(name)
                    safe(s)
                    check(stat.S_ISREG(s.st_mode) and s.st_nlink == 1)
            db = sqlite3.connect("file:notes.sqlite3?mode=ro", uri=True)
            db.execute("PRAGMA trusted_schema=OFF")
            db.execute("BEGIN")
            def one(q):
                return db.execute(q).fetchone()[0]
            check(one("PRAGMA page_size") * one("PRAGMA page_count") <= 4194304)
            os.fchdir(root)
            os.mkdir(sys.argv[2], 0o700)
            enter(sys.argv[2])
            dst = sqlite3.connect(".partial")
            db.backup(dst)
            db.close()
            dst.execute("PRAGMA trusted_schema=OFF")
            check(dst.execute("PRAGMA quick_check(1)").fetchone() == ("ok",))
            dst.execute("SELECT id,body FROM notes LIMIT 1")
            count = dst.execute("SELECT count(*) FROM notes").fetchone()[0]
            check(count <= 1000)
            dst.close()
            os.link(".partial", "notes.sqlite3")
            os.unlink(".partial")
            print("OE_ENV:COPY", count)
            '\s""";

    int backupNotes(String name, String destination) throws IOException {
        if (!isNotesProject(name) || !destination.matches("notes-backup-[0-9a-f]{6}"))
            throw new Problem("请重新选择便签项目。");
        begin().requireAdmin();
        String receipt = request(BACKUP + name + " " + destination + " </dev/null || fail BACKUP\n",
                "COPY ([0-9]{1,3}|1000)");
        return Integer.parseInt(receipt.substring(5));
    }

    private void checkCurrent() throws Problem {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) {
            throw new Problem("会话已切换或停止。请返回原实例重新检测。");
        }
    }

    // ttyS1 can stop near 4 KiB. Each short, complete stage requires its own acknowledgement.
    private void send(String script) throws IOException {
        checkCurrent();
        byte[] bytes = script.getBytes(US_ASCII);
        if (bytes.length > 2048) throw new Problem(INVALID);
        output.write(bytes);
        output.flush();
    }

    private String request(String script, String expected) throws IOException {
        send(script);
        String line = line(128);
        checkCurrent();
        switch (line) {
            case "OE_ENV:PTY_USER" -> throw new Problem("无法判定独立终端的账号权限，已停止检查。请重新连接实例。");
            case "OE_ENV:DISTRO" -> throw new Problem("实例系统与所选的 " + release.title + " 不符。请核对发行版。");
            case "OE_ENV:BASE_ERROR" -> throw new Problem("基础系统尚未就绪。请等待实例初始化完成后重试。");
            case "OE_ENV:PROJECT_ERROR" -> throw new Problem("工具已安装，但试建 Git 仓库或运行虚拟环境失败。请检查 /tmp 权限和可用空间。");
            case "OE_ENV:AUTH" -> throw new Problem("安装需要实例内现有的管理员权限和 APT。请检查实例配置。");
            case "OE_ENV:TRUST" -> throw new Problem("软件源配置无法验证。请先恢复发行版的签名源设置。");
            case "OE_ENV:INDEX" -> throw new Problem("无法刷新并验证软件源索引。请检查实例网络、时间和软件源，再重试。");
            case "OE_ENV:INSTALL" -> throw new Problem("APT 安装未完成。请检查网络、剩余空间及其他安装任务，再重新检测。");
            case "OE_ENV:BACKUP" -> throw new Problem("未能核验备份。请检查数据库、目录权限与可用空间。请勿使用未完成的副本。");
        }
        if (!line.matches("OE_ENV:" + expected)) throw new Problem(INVALID);
        return line.substring(7);
    }

    private String line(int limit) throws IOException {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            int next = input.read();
            if (next == -1) break;
            if (next == '\n') return result.toString();
            if (next != '\r') result.append((char) next);
        }
        throw new Problem(INVALID);
    }
}
