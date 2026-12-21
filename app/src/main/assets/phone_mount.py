"""Optional Linux FUSE 7.23+ adapter for the foreground phone directory.

Runs inside the private guest process. Only relative names and bounded requests
reach the same phone callbacks as the command client. No mount helper or daemon.
"""
import errno
import os
import select
import stat
import struct


def fail(code):
    raise OSError(code, os.strerror(code))


class PhoneMount:
    # Linux UAPI linux/fuse.h, native endian, fixed-width structures.
    LOOKUP, FORGET, GETATTR = 1, 2, 3
    OPEN, READ, WRITE, STATFS, RELEASE, FSYNC = 14, 15, 16, 17, 18, 20
    FLUSH, INIT, OPENDIR, READDIR, RELEASEDIR = 25, 26, 27, 28, 29
    CREATE, INTERRUPT, DESTROY, BATCH_FORGET = 35, 36, 38, 42
    BLOCK = 128 * 1024
    MAX_FILE = 4 * 1024 * 1024

    def __init__(self, root, fetch, create=None):
        import ctypes
        self.libc = ctypes.CDLL(None, use_errno=True)
        self.fetch = fetch
        self.create = create
        self.paths = {1: b""}
        self.ids = {b"": 1}
        self.pending = None
        self.listing = None
        self.uid, self.gid = os.getuid(), os.getgid()
        self.point = os.fsencode(root + "/files")
        self.fd = os.open("/dev/fuse", os.O_RDWR | os.O_CLOEXEC)
        self.mounted = False
        try:
            os.mkdir(self.point, 0o700)
            options = (f"fd={self.fd},rootmode=40000,user_id={self.uid},group_id={self.gid},"
                       f"default_permissions,max_read={self.BLOCK}").encode()
            # MS_NOSUID | MS_NODEV | MS_NOEXEC, and MS_RDONLY without consent.
            flags = 14 if create else 15
            if self.libc.mount(b"phone", self.point, b"fuse", flags, options):
                fail(ctypes.get_errno())
            self.mounted = True
            if not select.select([self.fd], [], [], 2)[0] or self.step() != self.INIT:
                fail(errno.EPROTO)
        except BaseException:
            self.close()
            raise

    def close(self):
        # Never walk or recursively remove the mountpoint, even on failure.
        self.pending = None
        if self.mounted:
            self.libc.umount2(self.point, 2 | 8)  # MNT_DETACH | UMOUNT_NOFOLLOW
            self.mounted = False
        if self.fd >= 0:
            os.close(self.fd)
            self.fd = -1
        try:
            os.rmdir(self.point)
        except OSError:
            pass

    def inode(self, path):
        if path not in self.ids:
            node = len(self.ids) + 1
            if node > 16384:
                fail(errno.ENOSPC)
            self.ids[path] = node
            self.paths[node] = path
        return self.ids[path]

    @staticmethod
    def child(parent, name):
        if not name or len(name) > 255 or name.startswith(b".") or any(
                x in name for x in (b"/", b"\\", b"\0")):
            fail(errno.EACCES)
        try:
            text = name.decode("utf-8")
        except UnicodeError:
            fail(errno.EINVAL)
        path = parent + b"/" + name if parent else name
        if (len(path) > 1440 or path.count(b"/") >= 16 or text != text.strip()
                or not text.isprintable()):
            fail(errno.EINVAL)
        return path

    def attrs(self, node):
        path = self.paths[node]
        if self.pending and self.pending["node"] == node:
            size = len(self.pending["data"])
        else:
            size = int(self.fetch("stat", path)) if path else -1
        if size < -1:
            fail(errno.EIO)  # unknown provider length: use phone cat
        directory = size == -1
        size = max(0, size)
        mode = (stat.S_IFDIR | (0o700 if self.create else 0o500)) if directory else stat.S_IFREG | 0o400
        return struct.pack("=6Q10I", node, size, (size + 511) // 512, 0, 0, 0,
                           0, 0, 0, mode, 2 if directory else 1, self.uid, self.gid, 0, 4096, 0)

    def entry(self, node):
        # Zero name/attribute TTL. New lookups always consult the provider.
        return struct.pack("=4Q2I", node, 1, 0, 0, 0, 0) + self.attrs(node)

    def readdir(self, path, offset, size):
        # A directory can span many kernel buffers. Reuse only this enumeration,
        # so paging does not repeatedly transfer thousands of names over the PTY.
        if not offset or self.listing is None or self.listing[0] != path:
            self.listing = (path, [b"./", b"../"] + self.fetch("ls", path).split(b"\n"))
        rows = self.listing[1]
        result = bytearray()
        for index in range(offset, len(rows)):
            row = rows[index]
            if not row:
                continue
            directory = row.endswith(b"/")
            name = row[:-1] if directory else row
            if index < 2:
                child = path if not index else path.rpartition(b"/")[0]
            else:
                try:
                    child = self.child(path, name)
                except OSError:
                    continue
            record = struct.pack("=QQII", self.inode(child), index + 1, len(name),
                                 4 if directory else 8) + name + bytes(-len(name) % 8)
            if len(result) + len(record) > size:
                break
            result.extend(record)
        return result

    def new_file(self, path, body):
        if not self.create:
            fail(errno.EROFS)
        if self.pending:
            fail(errno.EBUSY)
        flags, mode = struct.unpack_from("=II", body)
        if not stat.S_ISREG(mode):
            fail(errno.EACCES)
        child = self.child(path, body[16:-1])
        if child.endswith(b".") or any(c in body[16:-1] for c in b':*?"<>|'):
            fail(errno.EINVAL)
        # The kernel looked up a missing name. The phone checks again at commit.
        node = self.inode(child)
        self.pending = dict(node=node, data=bytearray(), error=0, done=False, flags=flags)
        return self.entry(node) + struct.pack("=QII", node, 1, 0)

    def write(self, node, body):
        pending = self.pending
        handle, offset, size = struct.unpack_from("=QQI", body)
        if not pending or node != pending["node"] or handle != node or pending["done"]:
            fail(errno.EROFS)
        if offset + size > self.MAX_FILE:
            pending["error"] = errno.EFBIG
        elif offset != len(pending["data"]) or size != len(body) - 40:
            pending["error"] = errno.EINVAL
        if pending["error"]:
            fail(pending["error"])
        pending["data"].extend(body[40:])
        return struct.pack("=II", size, 0)

    def finish(self, op, node, body):
        pending = self.pending
        handle, = struct.unpack_from("=Q", body)
        if not pending or node != pending["node"] or handle != node:
            return b""
        try:
            if pending["error"]:
                fail(pending["error"])
            # Shells often close a duplicated redirection FD before writing.
            # Never publish an empty prefix during that first flush.
            if (op == self.FLUSH and not pending["data"]
                    and pending["flags"] & os.O_TRUNC and not pending["flags"] & os.O_EXCL):
                return b""
            if not pending["done"]:
                pending["done"] = True
                try:
                    self.create(self.paths[node], bytes(pending["data"]))
                except OSError as error:
                    pending["error"] = error.errno or errno.EIO
                    raise
            return b""
        finally:
            if op == self.RELEASE:
                self.pending = None

    def dispatch(self, op, node, body):
        if op == self.INIT:
            major, minor, _, flags = struct.unpack_from("=IIII", body)
            if major != 7 or minor < 23:
                fail(errno.EPROTO)
            return struct.pack("=4I2H2I36x", 7, min(minor, 31), 0, flags & 32, 4, 3, self.BLOCK, 1)
        if op == self.INTERRUPT:
            fail(errno.EAGAIN)
        if op == self.DESTROY:
            return b""
        if node not in self.paths:
            fail(errno.ESTALE)
        path = self.paths[node]
        if op == self.LOOKUP:
            return self.entry(self.inode(self.child(path, body[:-1])))
        if op == self.GETATTR:
            return bytes(16) + self.attrs(node)
        if op in (self.OPEN, self.OPENDIR):
            flags, = struct.unpack_from("=I", body)
            if flags & (os.O_ACCMODE | os.O_TRUNC | os.O_APPEND):
                fail(errno.EROFS)
            # FOPEN_DIRECT_IO avoids serving stale page cache data.
            return struct.pack("=QII", 0, int(op == self.OPEN), 0)
        if op in (self.READ, self.READDIR):
            _, offset, size = struct.unpack_from("=QQI", body)
            if size > self.BLOCK:
                fail(errno.EINVAL)
            if op == self.READDIR:
                return self.readdir(path, offset, size)
            return self.fetch("read", path, offset, size)
        if op == self.CREATE:
            return self.new_file(path, body)
        if op == self.WRITE:
            return self.write(node, body)
        if op in (self.FLUSH, self.FSYNC, self.RELEASE):
            return self.finish(op, node, body)
        if op == self.RELEASEDIR:
            if self.listing is not None and self.listing[0] == path:
                self.listing = None
            return b""
        if op == self.STATFS:
            return struct.pack("=5Q3I28x", 0, 0, 0, 0, 0, 4096, 255, 4096)
        if op in (4, 6, 8, 9, 10, 11, 12, 13, 21, 24, 43, 45):
            fail(errno.EROFS)  # including chmod, rename, delete, link and truncate
        fail(errno.ENOSYS)

    def step(self):
        packet = os.read(self.fd, self.BLOCK + 4096)
        _, op, unique, node = struct.unpack_from("=IIQQ", packet)
        if op in (self.FORGET, self.BATCH_FORGET):
            return op
        try:
            data = self.dispatch(op, node, packet[40:])
            error = 0
        except OSError as exc:
            if op == self.INIT:
                raise
            error, data = -(exc.errno or errno.EIO), b""
        try:
            os.write(self.fd, struct.pack("=IiQ", len(data) + 16, error, unique) + data)
        except FileNotFoundError:
            pass  # kernel already abandoned an interrupted request
        return op
