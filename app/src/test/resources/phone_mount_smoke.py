"""Run inside an isolated guest as python3 -ISB phone_mount_smoke.py phone_mount.py."""
import errno
import os
import runpy
import select
import subprocess
import sys
import tempfile
import threading


def exercise(adapter, writable):
    data = bytes(range(256)) * 1025
    files = {b"docs/data.bin": data, b"hello": b"one"}
    writes = []

    def fetch(op, path, offset=0, size=0):
        if op == "ls":
            return b"docs/\nhello\n" if not path else b"data.bin\n"
        if path == b"docs":
            return b"-1"
        if path not in files:
            raise FileNotFoundError(errno.ENOENT, "missing")
        if op == "stat":
            return str(len(files[path])).encode()
        assert op == "read"
        return files[path][offset:offset + size]

    def create(path, body):
        if path in files:
            raise FileExistsError(errno.EEXIST, "exists")
        files[path] = body
        writes.append(path)

    with tempfile.TemporaryDirectory() as root:
        mount = adapter(root, fetch, create if writable else None)
        stop = threading.Event()

        def serve():
            while not stop.is_set():
                if select.select([mount.fd], [], [], 0.1)[0]:
                    mount.step()

        worker = threading.Thread(target=serve, daemon=True)
        worker.start()
        try:
            point = os.fsdecode(mount.point)
            with open("/proc/self/mountinfo", encoding="utf-8") as info:
                record = next(row for row in info if row.split()[4] == point)
            flags = set(record.split()[5].split(","))
            assert {"nosuid", "nodev", "noexec", "rw" if writable else "ro"} <= flags
            assert "allow_other" not in record

            def run(*argv, ok=True):
                proc = subprocess.run(argv, cwd=point, capture_output=True, timeout=5)
                assert (proc.returncode == 0) == ok, (argv, proc.returncode, proc.stderr)
                return proc.stdout

            assert run("ls", "-1") == b"docs\nhello\n"
            assert run("cat", "docs/data.bin") == data
            assert run("cat", "hello") == b"one"
            files[b"hello"] = b"new content"
            assert run("cat", "hello") == b"new content"
            run("sh", "-c", "printf BAD > hello", ok=False)
            run("rm", "hello", ok=False)
            run("mv", "hello", "renamed", ok=False)
            run("ln", "-s", "hello", "link", ok=False)
            run("sh", "-c", "printf BAD >> hello", ok=False)
            run("sh", "-c", "printf BAD > .secret", ok=False)
            run("cp", "docs/data.bin", "copy", ok=writable)
            if writable:
                assert run("cat", "copy") == data
                run("sh", "-c", "printf OK > docs/message")
                assert run("cat", "docs/message") == b"OK"
                run("sh", "-c", "head -c 4194305 /dev/zero > too-big", ok=False)
                assert writes == [b"copy", b"docs/message"]
            assert files[b"hello"] == b"new content"
        finally:
            stop.set()
            worker.join(timeout=2)
            mount.close()
        assert not os.path.ismount(point) and not os.path.exists(point)


if __name__ == "__main__":
    for enabled in (False, True):
        exercise(runpy.run_path(sys.argv[1])["PhoneMount"], enabled)
    print("PHONE_MOUNT_OK")
