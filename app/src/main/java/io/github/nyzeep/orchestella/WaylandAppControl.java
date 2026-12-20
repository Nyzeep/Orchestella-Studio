package io.github.nyzeep.orchestella;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/** W04 only. Each operation owns a new, short-lived PTY, never the foreground console. */
final class WaylandAppControl {
    private WaylandAppControl() {}

    enum Action {
        CUBE("正在启动立方体"), STOP("正在退出全屏应用"), FOOT("正在打开桌面终端");

        final String progress;
        Action(String progress) { this.progress = progress; }
    }

    enum Result {
        LAYERS("立方体已启动，正在接入全屏图层"),
        DESKTOP("立方体使用桌面合成。全屏接入需要单屏、正常方向和 1 倍或 2 倍缩放。"),
        STOPPED("全屏应用已退出，已返回桌面"),
        IDLE("没有正在运行的 wl-vk 应用"),
        TERMINAL("已启动桌面终端，请在桌面中查看"),
        BUSY("已有应用或图层占用。请选择「接入当前应用」，或先关闭原应用。"),
        NO_CHANNEL("独立控制通道不可用。请等待实例就绪、关闭多余的终端标签，或手动接入。"),
        NO_USER("无法验证普通桌面用户。请检查实例账号后重启桌面。"),
        NO_DESKTOP("Wayland 桌面尚未就绪。请刷新桌面后重试。"),
        NO_LAUNCHER("未找到可用的 wl-vk。请使用包含启动器的 W04 QA 包并重启实例。"),
        NO_CUBE("未安装 vkcube。请检查来宾的 vulkan-tools，或手动接入其他 Wayland 应用。"),
        NO_FOOT("未安装 foot。请检查来宾桌面组件。"),
        EARLY_EXIT("应用已提前退出。请在桌面终端检查 wl-vk 和 Vulkan 支持。"),
        TIMEOUT("操作超时。请检查桌面，再尝试接入或退出当前应用。"),
        FAILED("未能确认操作结果。请检查桌面后重试，或使用手动接入。");

        final String message;
        Result(String message) { this.message = message; }
    }

    static boolean supported(boolean isolated, String packageName, boolean entry, boolean umlDisplay) {
        return isolated && "io.github.nyzeep.orchestella.qa.w04".equals(packageName) && entry && umlDisplay;
    }

    static Result run(TerminalPtyHub hub, Action action, BooleanSupplier current)
            throws InterruptedException {
        if (hub == null || !hub.available() || !current.getAsBoolean()) return Result.NO_CHANNEL;
        ExecutionSession child;
        try {
            child = hub.open(120, 24, 4000);
        } catch (IOException unavailable) {
            return Result.NO_CHANNEL;
        }
        try {
            return exchange(child.terminalOutput(), child.terminalInput(), action, current);
        } catch (IOException closed) {
            return Result.FAILED;
        } finally {
            child.close();
        }
    }

    // The login shell may still be configuring its tty after CREATE. Wait for a split marker
    // from a fresh shell with echo disabled before sending the fixed program, as in LanSshGuest.
    private static final String PREPARE = "exec /bin/sh -c 'stty -echo || exit; "
            + "printf \"\\n%s%s\\n\" OEWL: READY; export ENV=/dev/null PS1= PS2=; exec /bin/sh -s 2>/dev/null'\r";

    static Result exchange(InputStream input, OutputStream output, Action action, BooleanSupplier current)
            throws IOException {
        if (!current.getAsBoolean()) return Result.FAILED;
        output.write(PREPARE.getBytes(StandardCharsets.US_ASCII));
        output.flush();
        if (!"READY".equals(receipt(input)) || !current.getAsBoolean()) return Result.NO_CHANNEL;
        // Bound each write on the UML serial link. Only the fixed program is assembled,
        // in memory, and a missing chunk or stale session cannot reach the launch line.
        for (int offset = 0; offset < PROGRAM.length(); offset += 512) {
            String block = PROGRAM.substring(offset, Math.min(offset + 512, PROGRAM.length()));
            String part = (offset == 0 ? "p=" : "p=$p") + "'" + block.replace("'", "'\\''")
                    + "'\nprintf '\\nOEWL:PART" + offset + "\\n'\n";
            output.write(part.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            if (!("PART" + offset).equals(receipt(input)) || !current.getAsBoolean()) return Result.FAILED;
        }
        String request = "[ \"${#p}\" = " + PROGRAM.length()
                + " ] && printf '%s' \"$p\" | /usr/bin/python3 -IB - " + action.name() + "\nexit\n";
        output.write(request.getBytes(StandardCharsets.US_ASCII));
        output.flush();
        return decode(action, receipt(input));
    }

    static Result decode(Action action, String code) {
        for (Result result : Result.values()) {
            if (!result.name().equals(code)) continue;
            return switch (result) {
                case LAYERS, DESKTOP -> action == Action.CUBE ? result : Result.FAILED;
                case STOPPED, IDLE -> action == Action.STOP ? result : Result.FAILED;
                case TERMINAL -> action == Action.FOOT ? result : Result.FAILED;
                default -> result;
            };
        }
        return Result.FAILED;
    }

    private static String receipt(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int n = 0; n < 16384; n++) {
            int b = input.read();
            if (b < 0) break;
            if (b == '\n') {
                if (line.toString().startsWith("OEWL:")) return line.substring(5);
                line.setLength(0);
            } else if (b != '\r' && line.length() < 128) line.append((char) b);
        }
        return "";
    }

    // Only the root-owned instance-user marker is read before dropping privileges. After
    // that, use the same runtime directory and desktop-clients.json as feature-session.py.
    // No caller input, account name, credential, process output or path is returned to Android.
    private static final String PROGRAM = """
            import json, os, pwd, re, shutil, stat, subprocess as sp, sys, time
            from pathlib import Path

            def done(code):
                print('OEWL:' + code, flush=True)
                sys.exit()

            def read_file(path, owner, limit):
                with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as f:
                    s = os.fstat(f.fileno())
                    if not stat.S_ISREG(s.st_mode) or s.st_uid != owner or stat.S_IMODE(s.st_mode) != 0o600:
                        raise ValueError()
                    data = f.read(limit + 1)
                    if len(data) > limit: raise ValueError()
                    return data.decode('ascii')

            try:
                name = read_file('/etc/orchestella/instance-user', 0, 17)
                if not re.fullmatch('[a-z_][a-z0-9_-]{1,15}\\n?', name): done('NO_USER')
                user = pwd.getpwnam(name.rstrip())
                uid, gid = user.pw_uid, user.pw_gid
                if not (1000 <= uid < 65534 and 0 < gid < 65534 and user.pw_dir == '/home/' + user.pw_name
                        and user.pw_shell in ('/bin/sh', '/bin/bash', '/usr/bin/bash')):
                    done('NO_USER')
                os.initgroups(user.pw_name, gid)
                os.setgid(gid)
                os.setuid(uid)
                if os.geteuid() != uid or os.getegid() != gid or 0 in os.getgroups(): done('NO_USER')
                os.umask(0o077)
                os.chdir(user.pw_dir)
            except (OSError, KeyError, ValueError):
                done('NO_USER')

            runtime = Path('/run/user') / str(uid)
            directory = runtime / 'orchestella'
            layers = directory / 'orchestella-layers.sock'
            stop = directory / 'wl-vk-stop.sock'
            exe = '/run/orchestella/bin/wl-vk'
            op = sys.argv[1]
            os.environ.clear()
            os.environ.update(HOME=user.pw_dir, USER=user.pw_name, LOGNAME=user.pw_name, SHELL=user.pw_shell,
                PATH='/usr/bin:/bin:/run/orchestella/bin', LC_ALL='C.UTF-8', XDG_SESSION_TYPE='wayland',
                XDG_RUNTIME_DIR=str(runtime), DBUS_SESSION_BUS_ADDRESS='unix:path=' + str(runtime / 'bus'))
            io = dict(stdin=sp.DEVNULL, stdout=sp.DEVNULL, stderr=sp.DEVNULL)

            def socket_owned(path):
                try: s = path.lstat()
                except FileNotFoundError: return False
                return stat.S_ISSOCK(s.st_mode) and s.st_uid == uid

            try:
                for folder in (runtime, directory):
                    s = folder.lstat()
                    if not stat.S_ISDIR(s.st_mode) or s.st_uid != uid or stat.S_IMODE(s.st_mode) != 0o700:
                        done('NO_DESKTOP')
                if op != 'FOOT' and (not os.access(exe, os.X_OK) or os.path.islink(exe)):
                    done('NO_LAUNCHER')
                if op == 'STOP':
                    if not socket_owned(stop): done('IDLE')
                    if sp.run([exe, '--stop'], timeout=5, **io).returncode: done('FAILED')
                    for _ in range(50):
                        if not os.path.lexists(stop) and not os.path.lexists(layers): done('STOPPED')
                        time.sleep(.1)
                    done('TIMEOUT')
                display = json.loads(read_file(directory / 'desktop-clients.json', uid, 4096))['display']
                if not re.fullmatch('wayland-[0-9]{1,4}', display) or not socket_owned(runtime / display):
                    done('NO_DESKTOP')
                os.environ['WAYLAND_DISPLAY'] = display
            except sp.TimeoutExpired:
                done('TIMEOUT')
            except (OSError, KeyError, TypeError, ValueError):
                done('NO_DESKTOP')

            if op == 'FOOT':
                if not os.access('/usr/bin/foot', os.X_OK): done('NO_FOOT')
                child = sp.Popen(['/usr/bin/foot'], start_new_session=True, **io)
                time.sleep(.4)
                done('TERMINAL' if child.poll() is None else 'FAILED')
            if op != 'CUBE': done('FAILED')
            if os.path.lexists(layers) or os.path.lexists(stop): done('BUSY')
            if not (shutil.which('vkcube-wayland') or shutil.which('vkcube')): done('NO_CUBE')
            profile = 'if [ -r /etc/profile.d/10-orchestella-graphics.sh ]; then . /etc/profile.d/10-orchestella-graphics.sh; fi; '
            child = sp.Popen(['/bin/sh', '-c', profile + 'unset DISPLAY XAUTHORITY WAYLAND_SOCKET; exec /run/orchestella/bin/wl-vk'],
                             start_new_session=True, **io)
            for _ in range(120):
                if child.poll() is not None: done('EARLY_EXIT')
                if socket_owned(stop) and socket_owned(layers): done('LAYERS')
                time.sleep(.1)
            if socket_owned(stop): done('DESKTOP')
            child.terminate()
            done('TIMEOUT')
            """;
}
