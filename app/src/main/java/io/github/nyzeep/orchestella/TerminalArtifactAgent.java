package io.github.nyzeep.orchestella;

/** Fixed Python 3 reader. The only writable stream is the private PTY. */
final class TerminalArtifactAgent {
    private TerminalArtifactAgent() {}

    static final String PROGRAM = """
            import hashlib, os, re, signal, stat, sys, unicodedata as ud

            def reply(text):
                print("OE_ARTIFACT:" + text)

            def require(ok, error="VERIFY"):
                if not ok:
                    reply("E" + error)
                    sys.exit(1)

            def read():
                signal.alarm(120)
                line = sys.stdin.buffer.readline(2049)
                require(line.endswith(b"\\n") and len(line) <= 2048)
                return line[:-1]

            def component(name):
                return (name and len(name.encode("utf-8")) <= %LEAF%
                        and (name[0].isalpha() or name[0].isdecimal())
                        and ".." not in name and not name.endswith(".")
                        and all(c in "_.-" or c.isalpha() or c.isdecimal() or ud.category(c)[0] == "M" for c in name))

            def stamp(s):
                return (s.st_dev, s.st_ino, s.st_uid, s.st_gid, s.st_mode,
                        s.st_nlink, s.st_size, s.st_mtime_ns, s.st_ctime_ns)

            def directory(parent, leaf):
                fd = os.open(leaf, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent)
                info = os.fstat(fd)
                require(info.st_uid in (0, os.geteuid()) and not info.st_mode & 0o022, "ACCESS")
                return fd

            # O_PATH pins without opening a device or blocking on a pipe. Only a checked
            # regular inode is reopened through our own proc descriptor, never by name.
            def regular(parent, leaf):
                ref = os.open(leaf, os.O_PATH | os.O_NOFOLLOW, dir_fd=parent)
                info = os.fstat(ref)
                require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "ACCESS")
                fd = os.open("/proc/self/fd/" + str(ref), os.O_RDONLY | os.O_NONBLOCK | os.O_NOCTTY)
                require(stamp(os.fstat(fd)) == stamp(info))
                os.close(ref)
                return fd, info

            def private_user():
                import pwd
                user = pwd.getpwnam(account)
                uid, gid = user.pw_uid, user.pw_gid
                require(1000 <= uid < 65534 and 0 < gid < 65534 and user.pw_name == account
                        and user.pw_dir == "/home/" + account and user.pw_shell in
                        ("/bin/sh", "/bin/bash", "/usr/bin/bash"), "ACCESS")
                require(os.fstat(mount).st_uid == 0, "ACCESS")
                if os.geteuid() == 0:
                    etc = directory(None, "/etc")
                    config = directory(etc, "orchestella")
                    marker, info = regular(config, "instance-user")
                    require(info.st_uid == 0 and stat.S_IMODE(info.st_mode) == 0o600, "ACCESS")
                    value = os.read(marker, 18)
                    require(len(value) == info.st_size and value in (account.encode(), account.encode() + b"\\n")
                            and stamp(os.lstat("instance-user", dir_fd=config)) == stamp(info), "ACCESS")
                    os.close(marker)
                    os.close(config)
                    os.close(etc)
                    os.setgroups([])
                    os.setgid(gid)
                    os.setuid(uid)
                require(os.getresuid() == (uid, uid, uid) and os.getresgid() == (gid, gid, gid)
                        and 0 not in os.getgroups(), "ACCESS")
                os.chdir("/")

            def pin(parent, leaf):
                fd = directory(parent, leaf)
                chain.append((parent, leaf, stamp(os.fstat(fd))))
                return fd

            def member(info):
                require(info.st_dev == base.st_dev, "ACCESS")
                if account:
                    require(info.st_uid == os.geteuid() and not info.st_mode & 0o022, "ACCESS")

            def verify():
                for parent, leaf, expected in chain:
                    require(stamp(os.lstat(leaf, dir_fd=parent)) == expected)
                require(stamp(os.fstat(src)) == original)

            def stream():
                digest = hashlib.sha256()
                count = 0
                verify()
                reply(tag + " SIZE " + str(size))
                while count < size:
                    require(read() == b"NEXT " + str(count).encode())
                    require(stamp(os.fstat(src)) == original)
                    reply(tag + " DATA " + str(count))
                    end = min(count + %WINDOW%, size)
                    while count < end:
                        chunk = os.read(src, end - count)
                        require(chunk)
                        count += len(chunk)
                        digest.update(chunk)
                        data = memoryview(chunk)
                        while data:
                            written = os.write(1, data)
                            require(written > 0)
                            data = data[written:]
                require(read() == b"CHECK " + str(size).encode() and not os.read(src, 1))
                verify()
                reply(tag + " DONE " + str(count) + " " + digest.hexdigest())

            signal.signal(signal.SIGHUP, signal.SIG_DFL)
            signal.signal(signal.SIGALRM, signal.SIG_DFL)
            require(sys.getfilesystemencoding() == "utf-8" and hasattr(os, "O_PATH"), "TOOLS")
            reply("READY")
            try:
                checksum, request = read().split(b" ", 1)
                tag = hashlib.sha256(request).hexdigest()
                require(checksum == tag.encode())
                nonce, user, path = request.decode("utf-8").split(" ")
                require(re.fullmatch(r"[0-9a-f-]{36}", nonce))
                account = "" if user == "-" else user
                require(user == "-" or (re.fullmatch("[a-z_][a-z0-9_-]{1,15}", account)
                        and account not in ("root", "nobody")), "ACCESS")
                parts = path.split("/")
                require(len(parts) <= %DEPTH% and all(component(s) for s in parts), "ACCESS")
                chain = []
                mount = pin(None, sys.argv[1])
                if account:
                    private_user()
                parent = pin(mount, "oe-projects" if account else "exchange")
                base = os.fstat(parent)
                if account:
                    require(base.st_uid == os.geteuid() and base.st_gid == os.getegid()
                            and stat.S_IMODE(base.st_mode) == 0o700, "ACCESS")
                for part in parts[:-1]:
                    parent = pin(parent, part)
                    member(os.fstat(parent))
                src, info = regular(parent, parts[-1])
                member(info)
                original = stamp(info)
                chain.append((parent, parts[-1], original))
                size = info.st_size
                require(0 <= size <= %LIMIT%, "SIZE")
                stream()
            except (OSError, KeyError, ValueError):
                require(False, "ACCESS")
            """.replace("%WINDOW%", Integer.toString(TerminalArtifactProtocol.WINDOW))
            .replace("%LIMIT%", Long.toString(TerminalArtifactProtocol.LIMIT))
            .replace("%DEPTH%", Integer.toString(ProjectRules.DEPTH + 1))
            .replace("%LEAF%", Integer.toString(ProjectRules.LEAF_BYTES));
}
