package io.github.nyzeep.orchestella;

/** Fixed Python 3 helper for the dedicated Linux PTY. All requests are data on stdin. */
final class TerminalProjectGuest {
    private TerminalProjectGuest() {}

    private static final String BODY = TerminalProjectProtocol.limits("""
            import hashlib, os, signal, stat, struct, sys, unicodedata as ud

            window = %WINDOW%
            folder = "oe-projects" if account else "exchange"

            def reply(text):
                print("OE_PROJECT:" + text)

            def require(ok, error="VERIFY"):
                if not ok:
                    reply("E" + error)
                    sys.exit(1)

            def read():
                row = sys.stdin.buffer.readline(1026)
                require(row.endswith(b"\\n") and len(row) <= 1025)
                return row[:-1]

            def digest(data):
                return hashlib.sha256(data).hexdigest()

            def valid(name):
                return (name and len(name.encode("utf-8")) <= %LEAF%
                        and (name[0].isalpha() or name[0].isdecimal())
                        and ".." not in name and not name.endswith(".")
                        and all(c in "_.-" or c.isalpha() or c.isdecimal() or ud.category(c)[0] == "M" for c in name))

            def alias(name):
                return ud.normalize("NFC", ud.normalize("NFC", name).lower().upper())

            def check(path, seen):
                require(len(seen) < %COUNT% and path.count("/") < %DEPTH%, "SIZE")
                for part in path.split("/"):
                    require(valid(part) or part in (".gitignore", ".editorconfig"), "UNSAFE")
                require(alias(path) not in seen, "UNSAFE")
                seen.add(alias(path))

            def receive(size, expected):
                require(0 <= size <= %MAX_PACKET%, "SIZE")
                # File values are views into the one verified allocation.
                packet = memoryview(bytearray(size))
                for pos in range(0, size, %UPLOAD%):
                    reply("NEXT " + str(pos))
                    block = packet[pos:pos+%UPLOAD%]
                    require(sys.stdin.buffer.readinto(block) == len(block))
                require(digest(packet) == expected)
                files, seen = {}, set()
                offset = total = 0
                while offset < size:
                    length, count = struct.unpack_from(">ii", packet, offset)
                    offset += 8
                    require(1 <= length <= %MAX_PATH% and -1 <= count <= %EACH%, "SIZE")
                    total += max(0, count)
                    require(total <= %TOTAL% and offset + length + max(0, count) <= size, "SIZE")
                    path = bytes(packet[offset:offset+length]).decode("utf-8")
                    require(not files or path > previous, "UNSAFE")
                    previous = path
                    offset += length
                    check(path, seen)
                    parent = path.rpartition("/")[0]
                    require(not parent or files.get(parent, False) is None, "UNSAFE")
                    files[path] = None if count < 0 else packet[offset:offset+count]
                    offset += max(0, count)
                return files

            # Pin every directory. Never reopen a multi-component path or follow a link.
            def trusted(info):
                return (stat.S_ISDIR(info.st_mode) and info.st_uid in (0, os.geteuid())
                        and not info.st_mode & 0o022)

            def directory(parent, leaf):
                fd = os.open(leaf, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent)
                require(trusted(os.fstat(fd)), "UNSAFE")
                return fd

            def same(parent, leaf, info):
                return os.path.samestat(os.lstat(leaf, dir_fd=parent), info)

            def private_user():
                import pwd
                try:
                    user = pwd.getpwnam(account)
                    uid, gid = user.pw_uid, user.pw_gid
                    require(1000 <= uid < 65534 and 0 < gid < 65534 and user.pw_name == account
                            and user.pw_dir == "/home/" + account and user.pw_shell in
                            ("/bin/sh", "/bin/bash", "/usr/bin/bash"), "ACCOUNT")
                    require(os.fstat(mount).st_uid == 0, "ACCOUNT")
                    if os.geteuid() == 0:
                        etc = directory(None, "/etc")
                        config = directory(etc, "orchestella")
                        flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOCTTY
                        with os.fdopen(os.open("instance-user", flags, dir_fd=config), "rb") as f:
                            info = os.fstat(f.fileno())
                            require(stat.S_ISREG(info.st_mode) and info.st_uid == 0 and info.st_nlink == 1
                                    and stat.S_IMODE(info.st_mode) == 0o600, "ACCOUNT")
                            require(f.read(18) in (account.encode(), account.encode() + b"\\n"), "ACCOUNT")
                        os.close(config)
                        os.close(etc)
                        if method == "PUT":
                            try:
                                os.mkdir(folder, 0o700, dir_fd=mount)
                            except FileExistsError:
                                pass
                            else:
                                # Only the new directory under the root-owned, pinned parent.
                                fresh = directory(mount, folder)
                                info = os.fstat(fresh)
                                require(info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o700 and
                                        same(mount, folder, info) and not os.listdir(fresh), "ACCOUNT")
                                os.fchown(fresh, uid, gid)
                                os.close(fresh)
                        os.setgroups([])
                        os.setgid(gid)
                        os.setuid(uid)
                    require(os.getresuid() == (uid, uid, uid) and os.getresgid() == (gid, gid, gid)
                            and 0 not in os.getgroups(), "ACCOUNT")
                    os.chdir("/")
                except (OSError, KeyError, ValueError):
                    require(False, "ACCOUNT")

            def here():
                for parent, leaf, fd in ((None, sys.argv[1], mount), (mount, folder, base)):
                    info = os.fstat(fd)
                    require(trusted(info) and same(parent, leaf, info), "BASE")
                if account:
                    require(info.st_uid == os.geteuid() and info.st_gid == os.getegid()
                            and stat.S_IMODE(info.st_mode) == 0o700, "ACCOUNT")

            def slot(writing):
                here()
                found = False
                with os.scandir(base) as children:
                    for item in children:
                        if alias(item.name) == alias(name):
                            require(not writing, "EXISTS")
                            require(item.name == name, "UNSAFE")
                            found = True
                require(writing or found, "MISSING")

            def stamp(s):
                return (s.st_dev, s.st_ino, s.st_mode, s.st_nlink, s.st_size, s.st_mtime_ns, s.st_ctime_ns)

            def snapshot(root, verify=None):
                files, marks, seen = {}, {}, set()
                total = 0

                def visit(parent, leaf, path):
                    nonlocal total
                    if path:
                        check(path, seen)
                    info = os.lstat(leaf, dir_fd=parent)
                    require(info.st_dev == os.fstat(base).st_dev, "UNSAFE")
                    if account:
                        require(info.st_uid == os.geteuid() and not info.st_mode & 0o022, "UNSAFE")
                    marks[path] = stamp(info)
                    if stat.S_ISDIR(info.st_mode):
                        fd = directory(parent, leaf)
                        try:
                            require(stamp(os.fstat(fd)) == marks[path])
                            if path:
                                files[path] = None
                            with os.scandir(fd) as children:
                                for item in children:
                                    visit(fd, item.name, path + "/" + item.name if path else item.name)
                        finally:
                            os.close(fd)
                    else:
                        require(path and stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "UNSAFE")
                        total += info.st_size
                        require(info.st_size <= %EACH% and total <= %TOTAL%, "SIZE")
                        flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_NOCTTY
                        with os.fdopen(os.open(leaf, flags, dir_fd=parent), "rb") as src:
                            require(stamp(os.fstat(src.fileno())) == marks[path])
                            if verify is None:
                                files[path] = src.read(info.st_size)
                                require(len(files[path]) == info.st_size)
                            else:
                                data = verify.get(path)
                                require(data is not None and len(data) == info.st_size)
                                for pos in range(0, len(data), window):
                                    block = memoryview(data)[pos:pos+window]
                                    require(src.read(len(block)) == block)
                                files[path] = data
                            require(not src.read(1))
                    require(stamp(os.lstat(leaf, dir_fd=parent)) == marks[path])

                visit(base, root, "")
                require(verify is None or files == verify)
                return files, marks

            def records(files):
                for path, data in sorted(files.items()):
                    key = path.encode("utf-8")
                    yield struct.pack(">ii", len(key), -1 if data is None else len(data))
                    yield key
                    if data:
                        yield data

            def download():
                slot(False)
                files, marks = snapshot(name)
                size, checksum = 0, hashlib.sha256()
                for part in records(files):
                    size += len(part)
                    checksum.update(part)
                reply("DATA " + str(size) + " " + checksum.hexdigest())
                block = memoryview(bytearray(window))
                pos = used = 0
                for part in records(files):
                    src = memoryview(part)
                    while src:
                        n = min(window - used, len(src))
                        block[used:used+n] = src[:n]
                        src = src[n:]
                        used += n
                        if used == window or pos + used == size:
                            require(read() == b"NEXT " + str(pos).encode("ascii"))
                            pending = block[:used]
                            while pending:
                                sent = sys.stdout.buffer.write(pending)
                                require(sent)
                                pending = pending[sent:]
                            pos += used
                            used = 0
                require(read() == b"CHECK")
                slot(False)
                require(snapshot(name, files)[1] == marks)
                here()

            def upload(size, expected):
                try:
                    import ctypes, errno, fcntl
                    libc = ctypes.CDLL(None, use_errno=True)
                    rename = libc.renameat2
                except (ImportError, AttributeError):
                    require(False, "TOOLS")
                slot(True)
                files = receive(size, expected)
                stage = ".oe-project-" + os.urandom(12).hex()
                created = []

                def mkdir(parent, leaf):
                    os.mkdir(leaf, 0o700, dir_fd=parent)
                    fd = directory(parent, leaf)
                    created.append((parent, leaf, os.fstat(fd), os.rmdir))
                    return fd

                try:
                    here()
                    dirs = {"": mkdir(base, stage)}
                    for path, data in files.items():
                        parent, _, leaf = path.rpartition("/")
                        fd = dirs[parent]
                        if data is None:
                            dirs[path] = mkdir(fd, leaf)
                        else:
                            flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW
                            out = os.open(leaf, flags, 0o600, dir_fd=fd)
                            created.append((fd, leaf, os.fstat(out), os.unlink))
                            with os.fdopen(out, "wb") as dst:
                                dst.write(data)
                    marks = snapshot(stage, files)[1]
                    reply("VERIFIED " + expected)
                    require(read() == b"PUBLISH")
                    # Serialize case-insensitive checks between app writers. The kernel
                    # must also refuse an external writer's new file or empty directory.
                    fcntl.flock(base, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    slot(True)
                    require(snapshot(stage, files)[1] == marks and same(base, stage, os.fstat(dirs[""])))
                    here()
                    if rename(base, stage.encode(), base, name.encode(), 1) != 0:  # RENAME_NOREPLACE
                        require(False, "EXISTS" if ctypes.get_errno() == errno.EEXIST else "IO")
                    created.clear()
                    here()
                    require(same(base, name, os.fstat(dirs[""])))
                finally:
                    # Never recursively remove user-controlled contents on hangup or conflict.
                    for parent, leaf, info, remove in reversed(created):
                        try:
                            if same(parent, leaf, info):
                                remove(leaf, dir_fd=parent)
                        except OSError:
                            pass

            signal.signal(signal.SIGHUP, signal.SIG_IGN)
            os.umask(0o077)
            reply("READY")
            try:
                fields = read().decode("utf-8").split(" ")
                method, name, checksum = fields[:3]
                require((method == "PUT" and len(fields) == 5) or (method == "GET" and len(fields) == 3))
                request = " ".join(fields[:2] + fields[3:])
                require(valid(name) and digest(request.encode("utf-8")) == checksum)
                try:
                    mount = directory(None, sys.argv[1])
                    if account:
                        private_user()
                    elif method == "PUT":
                        try:
                            os.mkdir("exchange", 0o700, dir_fd=mount)
                        except FileExistsError:
                            pass
                    base = directory(mount, folder)
                    here()
                except FileNotFoundError:
                    require(False, "MISSING" if method == "GET" else "BASE")
                except OSError:
                    require(False, "BASE")
                if method == "PUT":
                    upload(int(fields[3]), fields[4])
                else:
                    download()
                reply("DONE")
            except (ValueError, struct.error):
                require(False)
            except OSError:
                require(False, "IO")
            """);

    static final String PROGRAM = "account = \"\"\n" + BODY;

    static String program(String account) {
        if (account == null) return PROGRAM;
        if (!account.matches("[a-z_][a-z0-9_-]{1,15}") || account.equals("root") || account.equals("nobody")) {
            throw new IllegalArgumentException("invalid project account");
        }
        return "account = \"" + account + "\"\n" + BODY;
    }
}
