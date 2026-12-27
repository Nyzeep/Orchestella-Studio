#!/usr/bin/env python3
"""Run inside a disposable Linux guest. No device transport, package or power actions."""
import argparse
from contextlib import closing, contextmanager
import errno
import hashlib
import http.client
import json
import os
from pathlib import Path
import platform
import re
import secrets
import select
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import time


SOURCE = Path(__file__).resolve().with_name("daily_project")
INPUT = "2,350\n3,200\n1,75\n"
FULL = "6,1375,1306"
INCREMENTAL = "6,1375,1238"
HOST = "127.0.0.1"
CLOCK_SKEW_THRESHOLD_NS = 250_000_000
DATABASES = ("orders.db", "snapshot.db", "restored.db")
EVENT_LOCK = threading.Lock()


class Failure(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise Failure(reason)


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def cpu_ids(spec):
    cpus = []
    for group in spec.split(","):
        match = re.fullmatch(r"(\d+)(?:-(\d+))?", group)
        if not match:
            raise ValueError("bad CPU list")
        lo, hi = int(match[1]), int(match[2] or match[1])
        if hi < lo or hi >= 65536 or (cpus and lo <= cpus[-1]):
            raise ValueError("bad CPU range")
        cpus.extend(range(lo, hi + 1))
    return cpus


def memory():
    fields = {}
    for line in Path("/proc/meminfo").read_text().splitlines():
        if line.startswith(("MemTotal:", "MemAvailable:")):
            name, size, unit = line.split()
            if unit == "kB":
                fields[name] = int(size)
    return {"memTotalKiB": fields["MemTotal:"], "memAvailableKiB": fields["MemAvailable:"]}


def memory_safe():
    try:
        return memory()
    except (OSError, KeyError, ValueError):
        return None


def fd_count():
    try:
        return len(os.listdir("/proc/self/fd"))
    except OSError:
        return None


def port_status(port):
    if port is None:
        return "none"
    target = f"{int(port):04X}"
    found_table = False
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            lines = Path(table).read_text().splitlines()[1:]
        except OSError:
            continue
        found_table = True
        for line in lines:
            parts = line.split()
            if len(parts) >= 4 and parts[3] == "0A":
                _, port_hex = parts[1].rsplit(":", 1)
                if port_hex.upper() == target:
                    return "listening"
    return "closed" if found_table else "unknown"


def file_stat_entry(path, include_hash=True):
    try:
        st = path.lstat()
    except OSError as error:
        return {"exists": False, "error": type(error).__name__}
    entry = {"exists": True, "mtimeNs": st.st_mtime_ns, "ctimeNs": st.st_ctime_ns,
             "size": st.st_size, "ino": st.st_ino}
    if include_hash and path.is_file() and not path.is_symlink():
        try:
            entry["sha256"] = sha(path)
        except OSError as error:
            entry["hashError"] = type(error).__name__
    return entry


def snapshot_files(paths, include_hash=True):
    return {path.name: file_stat_entry(path, include_hash=include_hash) for path in paths}


def min_positive_mtime_diff_ns(entries):
    stamps = sorted({item["mtimeNs"] for item in entries if item.get("exists") and "mtimeNs" in item})
    diffs = [b - a for a, b in zip(stamps, stamps[1:]) if b > a]
    return min(diffs) if diffs else None


def ninja_log_snapshot(log, offset_before=None, inode_before=None, tail_bytes=4096):
    info = file_stat_entry(log, include_hash=False)
    info["offsetBefore"] = offset_before
    info["inodeBefore"] = inode_before
    info["inodeChanged"] = (inode_before is not None and info.get("exists")
                            and info.get("ino") != inode_before)
    if info.get("exists"):
        try:
            with log.open("rb") as stream:
                size = info["size"]
                if size > tail_bytes:
                    stream.seek(size - tail_bytes)
                info["tail"] = stream.read(tail_bytes).decode("utf-8", errors="replace")
        except OSError as error:
            info["readError"] = type(error).__name__
    return info


def ninja_deps_snapshot(build, max_chars=4000):
    deps = build / ".ninja_deps"
    info = file_stat_entry(deps, include_hash=False)
    try:
        proc = subprocess.run(["ninja", "-t", "deps"], cwd=build, timeout=30,
                              capture_output=True, text=True,
                              env=dict(PATH=os.environ["PATH"], HOME=str(build), LC_ALL="C"))
        info["exitCode"] = proc.returncode
        info["output"] = proc.stdout[:max_chars]
        if proc.stderr:
            info["stderrTail"] = proc.stderr[-800:]
    except (OSError, subprocess.SubprocessError) as error:
        info["error"] = type(error).__name__
    return info


def ninja_explain_dry_run(build, jobs):
    try:
        proc = subprocess.run(["ninja", "-d", "explain", "-n", "-j", str(jobs)], cwd=build,
                              timeout=30, capture_output=True, text=True,
                              env=dict(PATH=os.environ["PATH"], HOME=str(build), LC_ALL="C"))
        return {"exitCode": proc.returncode, "stdoutTail": proc.stdout[-800:],
                "stderrTail": proc.stderr[-2400:]}
    except (OSError, subprocess.SubprocessError) as error:
        return {"error": type(error).__name__}


def probe():
    distro = platform.freedesktop_os_release()
    online = cpu_ids(Path("/sys/devices/system/cpu/online").read_text().strip())
    args = Path("/proc/cmdline").read_text().split()
    counts = [arg[6:] for arg in args if arg.startswith("ncpus=")]
    require(not counts or (len(counts) == 1 and counts[0].isdigit()), "invalid_ncpus")
    return dict(distro=distro["ID"], version=distro.get("VERSION_ID"), arch=platform.machine(),
                uid=os.getuid(), euid=os.geteuid(), pid1=Path("/proc/1/comm").read_text().strip(),
                guestPageBytes=os.sysconf("SC_PAGE_SIZE"), online=online, onlineVcpus=len(online),
                sysconfVcpus=os.sysconf("SC_NPROCESSORS_ONLN"), affinity=sorted(os.sched_getaffinity(0)),
                ncpus=int(counts[0]) if counts else None,
                standalone="um.standalone=1" in args, **memory())


def check_cpus(info, expected):
    # The full UML launcher may consume ncpus. Never fill in the missing
    # command-line observation with the requested count or Ninja job limit.
    visible = info["ncpus"]
    require((visible == expected or (visible is None and info["standalone"]))
            and info["onlineVcpus"] == info["sysconfVcpus"] == expected
            and info["affinity"] == info["online"], "cpu_mismatch")


def identity(info):
    # Available memory may change. Account, processor selection and ABI must not.
    return {key: value for key, value in info.items() if key not in ("memTotalKiB", "memAvailableKiB")}


class Samples:
    """Use successful completion times and both window boundaries, including outages."""
    def __init__(self, start):
        self.start = self.last = start
        self.attempts = self.successes = self.gap = 0
        self.requests = []

    def add(self, at, ok, started):
        self.attempts += 1
        self.requests.append([round(1000 * (at - self.start), 3), round(1000 * (at - started), 3), ok])
        if ok:
            self.successes += 1
            self.gap = max(self.gap, at - self.last)
            self.last = at

    def report(self, end):
        return dict(attempts=self.attempts, successes=self.successes, requests=self.requests,
                    errorRate=(self.attempts - self.successes) / self.attempts if self.attempts else None,
                    maxGapMs=round(1000 * max(self.gap, end - self.last), 3),
                    elapsedMs=round(1000 * (end - self.start), 3))


def request(port, run_id, record=None, *, expect_conflict=False):
    with closing(http.client.HTTPConnection(HOST, port, timeout=4)) as client:
        if record is None:
            client.request("GET", "/health")
        else:
            client.request("POST", "/build", json.dumps(record), {"X-Run": run_id})
        response = client.getresponse()
        if expect_conflict:
            require(response.status == 409, "transaction_not_rejected")
            return
        require(response.status == 200, "http_status")
        data = json.loads(response.read(256))
        require(data["run"] == run_id, "wrong_service")
        return data["rows"]


@contextmanager
def service(root, run_id, report, mode="read"):
    # A resumed workspace supplies data only. Never launch its scripts, Git or venv.
    python = root / "venv/bin/python" if mode == "new" else sys.executable
    api = root / "project/api.py" if mode == "new" else SOURCE / "api.py"
    cmd = [python, "-I", "-B", api, mode, run_id]
    report["listenerClosed"] = False
    port = None
    with subprocess.Popen(cmd, cwd=root, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as child:
        try:
            require(select.select([child.stdout], [], [], 30)[0], "api_timeout")
            hello = json.loads(child.stdout.readline())
            require(mode != "new" or hello["venv"], "missing_venv")
            port = hello["port"]
            yield port
        finally:
            child.stdin.close()
            try:
                child.wait(timeout=8)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
                raise Failure("api_shutdown")
            if port is not None:
                with socket.socket() as check:
                    check.settimeout(2)
                    report["listenerClosed"] = check.connect_ex((HOST, port)) == errno.ECONNREFUSED
        require(child.returncode == 0, "api_exit")
    require(report["listenerClosed"], "listener_close_unconfirmed")


def event(**fields):
    with EVENT_LOCK:
        print(json.dumps(fields, separators=(",", ":")), file=sys.stderr, flush=True)


def request_failure(error, port, samples):
    return dict(reason=str(error) if isinstance(error, Failure) else type(error).__name__,
                sample=samples.attempts, elapsedMs=samples.requests[-1][0],
                requestMs=samples.requests[-1][1], portStatus=port_status(port),
                meminfo=memory_safe(), fdCount=fd_count())


@contextmanager
def monitor(port, run_id, report, events):
    stop = threading.Event()
    samples = Samples(time.monotonic())
    available = [report["guest"]["memAvailableKiB"]]

    def observe():
        while True:
            started = time.monotonic()
            try:
                require(request(port, run_id) >= 0, "invalid_row_count")
            except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError, Failure) as error:
                samples.add(time.monotonic(), False, started)
                if "failedHealth" not in report:
                    report["failedHealth"] = request_failure(error, port, samples)
            else:
                samples.add(time.monotonic(), True, started)
            info = memory_safe()
            if info is None:
                report["monitorFailure"] = "memory_unavailable"
                return
            available[0] = min(available[0], info["memAvailableKiB"])
            if events:
                elapsed, latency, ok = samples.requests[-1]
                event(event="health", ok=ok, sample=samples.attempts, elapsedMs=elapsed,
                      requestMs=latency, memAvailableKiB=info["memAvailableKiB"])
            if stop.wait(1):
                return

    worker = threading.Thread(target=observe)
    worker.start()
    try:
        yield
        require(worker.is_alive(), "monitor_stopped")
    finally:
        stop.set()
        worker.join()
        report["health"] = samples.report(time.monotonic())
        report["minAvailableKiB"] = available[0]
    require("monitorFailure" not in report and report["health"]["errorRate"] == 0, "health_checks")


def execute(cwd, *args, stdin=None, trace=None):
    # Ignore user Git identity, signing, hooks, wrappers and build flags.
    if trace is not None:
        trace.clear()
    env = dict(PATH=os.environ["PATH"], HOME=str(cwd), LC_ALL="C", GIT_CONFIG_NOSYSTEM="1",
               GIT_CONFIG_GLOBAL=os.devnull, GIT_AUTHOR_DATE="2000-01-01T00:00:00Z",
               GIT_COMMITTER_DATE="2000-01-01T00:00:00Z", TMPDIR=str(cwd.parent))
    wall_start = time.time_ns()
    mono_start = time.monotonic_ns()
    try:
        result = subprocess.run(args, input=stdin, cwd=cwd, env=env, timeout=120,
                                capture_output=True, text=True)
    except (OSError, subprocess.SubprocessError) as error:
        if trace is not None:
            trace.update(cmd=list(map(str, args)), error=type(error).__name__,
                         wallStartNs=wall_start, wallEndNs=time.time_ns(),
                         monoStartNs=mono_start, monoEndNs=time.monotonic_ns())
            if isinstance(error, subprocess.TimeoutExpired):
                trace["stdoutTail"] = (error.stdout or b"")[-1600:].decode(errors="replace")
                trace["stderrTail"] = (error.stderr or b"")[-2400:].decode(errors="replace")
        raise
    wall_end = time.time_ns()
    mono_end = time.monotonic_ns()
    if trace is not None:
        trace.update(cmd=list(map(str, args)), exitCode=result.returncode,
                     stdoutTail=result.stdout[-1600:], stderrTail=result.stderr[-2400:],
                     wallStartNs=wall_start, wallEndNs=wall_end,
                     monoStartNs=mono_start, monoEndNs=mono_end)
    if result.returncode:
        print(result.stderr[-800:], file=sys.stderr)
        raise Failure("command_" + Path(args[0]).name)
    return result.stdout.strip()


def setup(root, report):
    root.mkdir(mode=0o700)
    src = root / "project"
    src.mkdir()
    for path in sorted(SOURCE.iterdir()):
        if path.suffix in (".c", ".h", ".py") or path.name == "CMakeLists.txt":
            # Normalize checkouts from Windows before creating the fixture commit.
            (src / path.name).write_bytes(path.read_bytes().replace(b"\r\n", b"\n"))
    report["versions"] = {cmd: execute(src, cmd, "--version").splitlines()[0]
                          for cmd in ("git", "cc", "cmake", "ninja")}
    report["versions"].update(python=platform.python_version(), sqlite=sqlite3.sqlite_version)
    execute(src, "git", "init", "-q", "--template=")
    execute(src, "git", "add", ".")
    execute(src, "git", "-c", "user.name=Daily", "-c", "user.email=",
            "commit", "-q", "-m", "Order report baseline")
    report["sourceCommit"] = execute(src, "git", "rev-parse", "HEAD")
    execute(src, sys.executable, "-I", "-m", "venv", "--without-pip", root / "venv")
    execute(src, "cmake", "-S", ".", "-B", "../build", "-G", "Ninja", "-DCMAKE_BUILD_TYPE=Release")


def build_round(root, jobs, result, port=None):
    src, build = root / "project", root / "build"
    binary = build / "orders"
    objdir = build / "CMakeFiles/orders.dir"
    log = build / ".ninja_log"
    source_paths = sorted(p for p in src.iterdir() if p.suffix in (".c", ".h") or p.name == "CMakeLists.txt")
    sources_before = snapshot_files(source_paths)
    sources_after = {}
    objects_before = {}
    objects_after = {}
    binary_before = {}
    binary_after = {}
    full_trace = {}
    recompact_trace = {}
    inc_trace = {}
    stage = "clean"
    round_wall_start = time.time_ns()
    round_mono_start = time.monotonic_ns()
    last_wall_ns = round_wall_start
    wall_backward_detected = False
    previous = None
    edit_delta_ns = None
    tick_wait_loops = 0
    newer_after_full = []
    offset_before = None
    inode_before = None
    built = []
    last_trace = {}

    def sample_clock():
        nonlocal last_wall_ns, wall_backward_detected
        wall_now = time.time_ns()
        mono_now = time.monotonic_ns()
        if wall_now < last_wall_ns:
            wall_backward_detected = True
        else:
            last_wall_ns = wall_now
        drift_ns = (wall_now - round_wall_start) - (mono_now - round_mono_start)
        skewed = (abs(drift_ns) > CLOCK_SKEW_THRESHOLD_NS
                  or wall_backward_detected
                  or bool(newer_after_full))
        return wall_now, mono_now, drift_ns, skewed

    def check_clock_skew():
        _, _, _, skewed = sample_clock()
        require(not skewed, "clock_skew")

    def capture_diagnostic():
        wall_end, mono_end, drift_ns, skewed = sample_clock()
        sources_after_diag = snapshot_files(source_paths)
        objects_after_diag = snapshot_files(sorted(objdir.glob("*.c.o")))
        binary_after_diag = file_stat_entry(binary)
        explain = inc_trace.get("stderrTail") or None
        if not explain:
            explain = ninja_explain_dry_run(build, jobs)
        return {
            "stage": stage,
            "exitCode": last_trace.get("exitCode"),
            "command": last_trace.get("cmd"),
            "sourcesBefore": sources_before,
            "sourcesAfter": sources_after_diag,
            "objectsBefore": objects_before,
            "objectsAfter": objects_after_diag,
            "binaryBefore": binary_before,
            "binaryAfter": binary_after_diag,
            "time": {
                "wallStartNs": round_wall_start,
                "wallEndNs": wall_end,
                "monoStartNs": round_mono_start,
                "monoEndNs": mono_end,
                "wallMinusMonoDriftMs": round(drift_ns / 1_000_000, 3),
                "wallBackwardDetected": wall_backward_detected,
                "clockSkewDetected": skewed,
                "previousPriceObjMtimeNs": previous,
                "editDeltaNs": edit_delta_ns,
                "tickWaitLoops": tick_wait_loops,
                "sourceNewerThanObjAfterFull": newer_after_full,
                "minPositiveMtimeDiffNs": min_positive_mtime_diff_ns(
                    [*sources_before.values(), *sources_after_diag.values(),
                     *objects_before.values(), *objects_after_diag.values(),
                     binary_before, binary_after_diag]),
            },
            "ninjaExplain": explain,
            "buildLog": {"full": full_trace, "recompact": recompact_trace, "incremental": inc_trace},
            "ninjaLog": ninja_log_snapshot(log, offset_before=offset_before, inode_before=inode_before),
            "ninjaDeps": ninja_deps_snapshot(build),
            "builtEntries": built,
            "meminfo": memory_safe(),
            "fdCount": fd_count(),
            "portStatus": port_status(port),
        }

    def compile_and_test(key, expected, trace, explain=False):
        nonlocal last_trace
        last_trace = trace
        cmd = ("ninja", "-d", "explain", "-j", str(jobs)) if explain else ("ninja", "-j", str(jobs))
        start = time.monotonic()
        execute(build, *cmd, trace=trace)
        result[key + "Ms"] = round(1000 * (time.monotonic() - start), 3)
        require(execute(src, binary, stdin=INPUT) == expected, key + "_output")
        result[key + "Sha256"] = sha(binary)
        return {p.name: sha(p) for p in objdir.glob("*.c.o")}

    try:
        execute(build, "ninja", "-t", "clean", trace=last_trace)
        require(not binary.exists() and not list(objdir.glob("*.c.o")), "clean_build")
        stage = "full"
        before = compile_and_test("full", FULL, full_trace)
        require(len(before) == 4, "missing_objects")
        objects_before = snapshot_files(sorted(objdir.glob("*.c.o")))
        binary_before = file_stat_entry(binary)
        # Detect a wall-clock backward jump (e.g. host time sync) where untouched
        # inputs appear newer than the objects just compiled from them.
        obj_mtimes = {name: item["mtimeNs"] for name, item in objects_before.items() if item.get("exists")}
        min_obj_mtime = min(obj_mtimes.values())
        for name, item in sources_before.items():
            if not item.get("exists"):
                continue
            if name.endswith(".c") and name + ".o" in obj_mtimes:
                if item["mtimeNs"] > obj_mtimes[name + ".o"]:
                    newer_after_full.append({"source": name, "sourceMtimeNs": item["mtimeNs"],
                                             "object": name + ".o", "objectMtimeNs": obj_mtimes[name + ".o"]})
            elif name.endswith(".h") and item["mtimeNs"] > min_obj_mtime:
                newer_after_full.append({"source": name, "sourceMtimeNs": item["mtimeNs"],
                                         "object": "min(*.c.o)", "objectMtimeNs": min_obj_mtime})
        check_clock_skew()
        stage = "edit"
        check_clock_skew()
        price = src / "price.c"
        original = price.read_text()
        price.write_text(original.replace("percent = 5", "percent = 10"))
        # A fast build and edit can share one filesystem tick. Wait for a real
        # timestamp change before timing Ninja, without assigning a future mtime.
        # Check clock skew on every iteration so a backward wall jump between
        # full and edit reports clock_skew immediately instead of stalling 3s.
        previous = (objdir / "price.c.o").stat().st_mtime_ns
        deadline = time.monotonic() + 3
        while price.stat().st_mtime_ns <= previous:
            check_clock_skew()
            require(time.monotonic() < deadline, "source_timestamp_stalled")
            tick_wait_loops += 1
            time.sleep(0.01)
            os.utime(price)
        check_clock_skew()
        edit_delta_ns = price.stat().st_mtime_ns - previous
        stage = "recompact"
        # Ninja may otherwise compact the log during a long series and invalidate
        # the offset for the next incremental build.
        last_trace = recompact_trace
        execute(build, "ninja", "-t", "recompact", trace=recompact_trace)
        stage = "incremental"
        with log.open("rb") as stream:
            inode_before = os.fstat(stream.fileno()).st_ino
            stream.seek(0, 2)
            offset_before = stream.tell()
            after = compile_and_test("incremental", INCREMENTAL, inc_trace, explain=True)
            inode_after = log.stat().st_ino
            built = [Path(row.split("\t")[3]).name for row in stream.read().decode().splitlines()
                     if len(row.split("\t")) >= 4]
        require(inode_after == inode_before, "ninja_log_replaced")
        check_clock_skew()
        stage = "verify"
        result["incrementalObjects"] = [name for name in built if name.endswith(".o")]
        changed = sorted(k for k in before.keys() | after.keys() if before.get(k) != after.get(k))
        if (result["incrementalObjects"] != ["price.c.o"] or "orders" not in built
                or before.keys() != after.keys() or changed != ["price.c.o"]
                or result["fullSha256"] == result["incrementalSha256"]):
            result.update(changedObjects=changed, linked="orders" in built, editDeltaNs=edit_delta_ns)
            raise Failure("incremental_rebuild")
        stage = "restore"
        # The last Ninja trace is still needed if checkout or status fails.
        last_trace = {}
        execute(src, "git", "checkout", "--", "price.c", trace=last_trace)
        require(not execute(src, "git", "status", "--porcelain", trace=last_trace), "dirty_checkout")
        _, _, drift_ns, skewed = sample_clock()
        require(not skewed, "clock_skew")
        sources_after = snapshot_files(source_paths, include_hash=False)
        objects_after = snapshot_files(sorted(objdir.glob("*.c.o")), include_hash=False)
        binary_after = file_stat_entry(binary, include_hash=False)
        result.update(
            objectsBefore=before, objectsAfter=after,
            builtEntries=built, ninjaExplain=inc_trace["stderrTail"],
            wallMinusMonoDriftMs=round(drift_ns / 1_000_000, 3),
            tickWaitLoops=tick_wait_loops,
            editDeltaNs=edit_delta_ns,
            minPositiveMtimeDiffNs=min_positive_mtime_diff_ns(
                [*sources_before.values(), *sources_after.values(),
                 *objects_before.values(), *objects_after.values(),
                 binary_before, binary_after]),
            portStatus=port_status(port),
        )
    except (Failure, OSError, subprocess.SubprocessError):
        result["diagnostic"] = capture_diagnostic()
        raise


def project_digest(root):
    # Read the original checkout (including Git) and venv without running them.
    # Keep links as links, e.g. the interpreter installed by venv.
    entries = []
    for name in ("project", "venv"):
        folder = root / name
        require(folder.is_dir() and not folder.is_symlink(), "missing_project")
        for path in sorted(folder.rglob("*")):
            if path.is_symlink():
                value = str(path.readlink())
            elif path.is_file():
                value = sha(path)
            elif path.is_dir():
                continue
            else:
                raise Failure("unexpected_project_entry")
            entries.append((str(path.relative_to(root)), path.lstat().st_mode, value))
    require(os.access(root / "venv/bin/python", os.X_OK), "missing_interpreter")
    return hashlib.sha256(json.dumps(entries).encode()).hexdigest()


def copy_database(root, source, target):
    # Never overwrite a database. Use SQLite's backup API in both directions.
    (root / target).touch(mode=0o600, exist_ok=False)
    with closing(sqlite3.connect((root / source).as_uri() + "?mode=ro", uri=True)) as db, \
            closing(sqlite3.connect(root / target)) as dest:
        db.backup(dest)


def verify_data(root, manifest):
    rows = manifest["rows"]
    files = set()
    for name in DATABASES:
        require((root / name).is_file() and not (root / name).is_symlink(), "not_a_database_file")
        st = (root / name).stat()
        require((st.st_dev, st.st_ino) not in files, "snapshot_alias")
        files.add((st.st_dev, st.st_ino))
        with closing(sqlite3.connect((root / name).as_uri() + "?mode=ro", uri=True)) as db:
            require(db.execute("PRAGMA integrity_check").fetchall() == [("ok",)], "sqlite_integrity")
            require(db.execute("SELECT run,committed FROM identity").fetchall() == [(manifest["run"], rows)],
                    "wrong_ledger")
            records = db.execute("SELECT seq,full,incremental FROM builds ORDER BY seq")
            for index in range(1, rows + 1):
                require(records.fetchone() == (index, FULL, INCREMENTAL), "row_mismatch")
            require(records.fetchone() is None, "extra_rows")
    binary = root / "build/orders"
    require(binary.is_file() and not binary.is_symlink() and os.access(binary, os.X_OK)
            and sha(binary) == manifest["binary"], "binary_drift")
    objects = root / "build/CMakeFiles/orders.dir"
    require({p.name: sha(p) for p in objects.glob("*.c.o") if p.is_file() and not p.is_symlink()}
            == manifest["objects"], "object_drift")
    require(project_digest(root) == manifest["project"], "project_drift")


def reopen(root, manifest, report):
    verify_data(root, manifest)
    for mode in ("read", "restored"):
        with service(root, manifest["run"], report, mode=mode) as port:
            require(request(port, manifest["run"]) == manifest["rows"], "reopen_" + mode)
    report.update(backupRestored=True, restoredRows=manifest["rows"], storageIntegrity="passed")


def boot_marker(run_id):
    boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
    require(bool(boot), "missing_boot_identity")
    return hashlib.sha256((run_id + boot).encode()).hexdigest()


@contextmanager
def write_window(report):
    samples = Samples(time.monotonic())
    try:
        yield samples
    finally:
        report["writes"] = samples.report(time.monotonic())


def run(args, report):
    def check_observer():
        require("failedHealth" not in report and "monitorFailure" not in report, "health_checks")
        if args.stop_file is not None:
            try:
                args.stop_file.lstat()
            except FileNotFoundError:
                return
            raise Failure("stop_requested")

    check_observer()
    root = args.workspace
    report.update(runId=secrets.token_hex(16), jobs=args.jobs, rounds=0, timings=[], roundSummaries=[])
    setup(root, report)
    run_id = report["runId"]
    with service(root, run_id, report, mode="new") as port:
        require(request(port, run_id) == 0, "initial_ledger")
        request(port, run_id, dict(seq=2, full=FULL, incremental=INCREMENTAL), expect_conflict=True)
        require(request(port, run_id) == 0, "transaction_rollback")
        report["rollbackVerified"] = True
        with monitor(port, run_id, report, args.events), write_window(report) as writes:
            until = writes.start + args.seconds
            while report["rounds"] < args.rounds or time.monotonic() < until:
                check_observer()
                result = {}
                try:
                    build_round(root, args.jobs, result, port=port)
                except (Failure, OSError, subprocess.SubprocessError):
                    if "diagnostic" in result:
                        result["diagnostic"].setdefault("portStatus", port_status(port))
                    report["failedBuild"] = dict(round=report["rounds"] + 1, **result)
                    raise
                seq = report["rounds"] + 1
                try:
                    check_observer()
                except (Failure, OSError):
                    report["uncommittedBuild"] = dict(round=seq, **result)
                    raise
                record = dict(seq=seq, full=FULL, incremental=INCREMENTAL)
                started = time.monotonic()
                try:
                    count = request(port, run_id, record)
                    require(count == seq, "ledger_count")
                except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError, Failure) as error:
                    writes.add(time.monotonic(), False, started)
                    report["failedWrite"] = dict(round=seq, build=result, **request_failure(error, port, writes))
                    raise
                writes.add(time.monotonic(), True, started)
                report.update(result, rounds=seq, rows=count)
                report["timings"].append([result["fullMs"], result["incrementalMs"]])
                summary = dict(round=seq, **result)
                report["roundSummaries"].append(summary)
                if args.events:
                    event(event="round", requestMs=writes.requests[-1][1], **summary)
            copy_database(root, "orders.db", "snapshot.db")
        require(request(port, run_id) == count, "post_backup")
    copy_database(root, "snapshot.db", "restored.db")
    manifest = dict(run=run_id, rows=count, boot=boot_marker(run_id), project=project_digest(root),
                    guest=identity(report["guest"]), requestedVcpus=args.expect_vcpus,
                    binary=report["incrementalSha256"], objects=report["objectsAfter"],
                    source=report["sourceCommit"])
    reopen(root, manifest, report)
    report["serviceRestarted"] = True
    check_observer()
    return manifest


def resume(args, report):
    root = args.workspace
    path = root / "receipt.json"
    data = path.read_bytes()
    require(hashlib.sha256(data).hexdigest() == args.seal, "receipt_mismatch")
    manifest = json.loads(data)
    require(manifest["guest"] == identity(report["guest"])
            and manifest["requestedVcpus"] == args.expect_vcpus, "guest_changed")
    run_id = manifest["run"]
    report.update(runId=run_id, rows=manifest["rows"], sourceCommit=manifest["source"],
                  bootChanged=manifest["boot"] != boot_marker(run_id))
    require(report["bootChanged"] or not args.require_reboot, "same_boot")
    reopen(root, manifest, report)
    report.update(seal=args.seal)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("probe", help="read the current Linux identity and resource limits")
    fresh = commands.add_parser("run", help="create and exercise a new private project")
    fresh.add_argument("--rounds", type=int, default=3, help="minimum number of paired builds")
    fresh.add_argument("--jobs", type=int, default=2, choices=(2, 4))
    fresh.add_argument("--seconds", type=int, default=0, help="minimum active build window")
    fresh.add_argument("--events", action="store_true", help="emit heartbeat JSON on stderr")
    fresh.add_argument("--stop-file", type=Path,
                       help="abort at a build boundary if a supervisor creates this marker")
    restart = commands.add_parser("resume", help="read a completed project after restart")
    restart.add_argument("--seal", required=True, help="seal captured from the original run")
    restart.add_argument("--require-reboot", action="store_true")
    for command in (fresh, restart):
        command.add_argument("workspace", type=Path)
        command.add_argument("--expect-vcpus", choices=(2, 4), type=int,
                             help="check the launcher's ncpus against online and allowed CPUs")
    args = parser.parse_args()
    report = dict(schema="orchestella.daily.v2", command=args.command, status="failed")
    try:
        require(sys.platform == "linux", "linux_required")
        guest = probe()
        if args.command == "probe":
            report.update(guest)
        else:
            report.update(guest=guest, requestedVcpus=args.expect_vcpus)
            if args.expect_vcpus is not None:
                check_cpus(guest, args.expect_vcpus)
            args.workspace = args.workspace.absolute()
            if args.command == "run":
                require(1 <= args.rounds <= 1000 and 0 <= args.seconds <= 43200, "invalid_duration")
                manifest = run(args, report)
            else:
                resume(args, report)
            report["endGuest"] = probe()
            if args.expect_vcpus is not None:
                check_cpus(report["endGuest"], args.expect_vcpus)
            require(identity(guest) == identity(report["endGuest"]), "guest_changed")
            if args.command == "run":
                path = args.workspace / "receipt.json"
                with path.open("x") as f:
                    json.dump(manifest, f, sort_keys=True)
                report["seal"] = sha(path)
        report["status"] = "passed"
    except Failure as error:
        report["failure"] = str(error)
    except (OSError, sqlite3.Error, http.client.HTTPException, KeyError, ValueError, TypeError,
            subprocess.SubprocessError) as error:
        report["failure"] = type(error).__name__
    print(json.dumps(report, sort_keys=True, separators=(",", ":")), flush=True)
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    sys.exit(main())
