#!/usr/bin/env python3
"""Orchestella guest feature CLI, v1. Fixed commands; no host content transport."""
from contextlib import contextmanager
import errno
import json
import os
from pathlib import Path, PurePosixPath
import re
import signal
import stat
import subprocess
import sys
import time
from types import SimpleNamespace

PROFILES = ("desktop-labwc", "podman", "code-server", "docker-cli", "docker-engine")
ACTIONS = ("probe", "install", "status", "start", "stop", "cancel", "confirm-frame", "resize", "expose", "unexpose", "recover")
PACKAGES = {
    # DW-04: pulseaudio belongs to the desktop profile. Without it the audio-relay
    # unit restart-loops against a missing 127.0.0.1:9104 endpoint (PCM=0); the
    # Debian desktop lane (orchestella-desktop-setup.sh) installs the same pair.
    "desktop-labwc": ("python3", "labwc", "wayvnc", "foot", "waybar", "fonts-dejavu-core", "fonts-noto-core", "dbus-user-session", "pulseaudio", "pulseaudio-utils", "wayland-utils", "grim", "wlr-randr", "wl-clipboard"),
    "podman": ("python3", "podman", "uidmap", "fuse-overlayfs", "slirp4netns", "passt", "netavark", "aardvark-dns", "dbus-user-session", "libseccomp2", "util-linux"),
    "code-server": ("python3", "ca-certificates", "libc6", "libstdc++6", "dbus-user-session"),
    "docker-cli": ("python3", "docker-cli"),
    "docker-engine": ("python3", "docker.io", "docker-cli", "containerd", "runc", "ca-certificates", "iptables", "nftables"),
}
UNITS = {
    "desktop-labwc": ("orchestella-desktop-compositor.service", "orchestella-desktop-wayvnc.service", "orchestella-display-relay.service", "orchestella-audio-relay.service"),
    "code-server": ("orchestella-code-server.service", "orchestella-code-server-relay.service"),
    "podman": (), "docker-cli": (),
    "docker-engine": ("containerd.service", "docker.service"),
}
# DW-03: the compositor and wayvnc own the desktop session and are installed as
# persistent user units (~/.config/systemd/user) under a lingered user manager,
# so they survive the start session instead of being transient. The two relays
# remain root system units: they are root supervisors (root-only token/device
# FDs plus privilege drop) and cannot run inside the user manager.
DESKTOP_USER_UNITS = ("orchestella-desktop-compositor.service", "orchestella-desktop-wayvnc.service")
# W4-03: PulseAudio runs as an independent persistent user unit outside UNITS[:3]
# and outside DESKTOP_USER_UNITS so DW-08 display readiness remains strictly decoupled.
DESKTOP_AUDIO_USER_UNIT = "orchestella-desktop-pulseaudio.service"
# DW-04: the guest payload cannot read repo files, so the PulseAudio session
# configuration is embedded here. Mirrors scripts/desktop/pulseaudio/default.pa
# (guarded by PulseAudioConfigVerifier); without it the stock session config
# never opens the fixed 127.0.0.1:9104 simple-protocol endpoint audio-relay needs.
PULSE_DEFAULT_PA = """#!/usr/bin/pulseaudio -nF
#
# DroidLayer Minimal Headless Audio Sink Configuration (PulseAudio)
# Milestone: Phase 3 (M3) - ADR-0013 & ADR-0018
#
# Performance & Footprint Guarantees:
# - Resident memory footprint <= 15MB
# - Cold startup time <= 500ms
# - Zero D-Bus / udev / systemd / native-TCP overhead
# - Fixed uncompressed PCM stream: 48000Hz, 16-bit signed LE, stereo, on 127.0.0.1:9104
#

.fail

# 1. High-efficiency headless null sink (acts as master virtual audio sink)
load-module module-null-sink sink_name=droidlayer_sink sink_properties=device.description="DroidLayer-Audio"
set-default-sink droidlayer_sink

# 2. Maintain a sink at all times so client applications never stall
load-module module-always-sink

# 3. Stream monitor output over simple-protocol-tcp (fixed 48kHz s16le stereo)
# Monitored source: droidlayer_sink.monitor
# Single second throughput: 48000 * 2 * 2 = 192,000 bytes/sec (~187.5 KB/s)
load-module module-simple-protocol-tcp rate=48000 format=s16le channels=2 source=droidlayer_sink.monitor record=true port=9104 listen=127.0.0.1

# 4. Standard local UNIX domain socket for guest desktop applications (Firefox, media players, foot)
load-module module-native-protocol-unix

.nofail
"""
DEFAULT_LABWC_RC_XML = '<?xml version="1.0"?><labwc_config><core><decoration>server</decoration></core><theme><name>Clearlooks</name></theme><keyboard><keybind key="W-Return"><action name="Execute" command="foot"/></keybind></keyboard></labwc_config>\n'
DEFAULT_LABWC_MENU_XML = '<?xml version="1.0" encoding="UTF-8"?>\n<openbox_menu><menu id="root-menu" label="Orchestella Desktop"><item label="Terminal (foot)"><action name="Execute" command="foot"/></item></menu></openbox_menu>\n'
STATES = ("planned", "installing", "installed", "starting", "awaiting-frame", "ready", "failed", "cancelled")
STATE_DIR = "/var/lib/orchestella/features"
PAYLOAD = "/usr/local/lib/orchestella"
DESKTOP_DRIVER = PAYLOAD + "/libvulkan_orchestella.so"
IDENTITY_FILE = "/etc/orchestella/instance-user"
MAX_LINE = 4096
MAX_OUTPUT = 65536
UML_DISPLAY_RELAY_PORT = 65354


class Failure(Exception):
    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class Cancelled(Failure):
    def __init__(self):
        super().__init__("cancelled")


def _code_bus_invocation(deadline, check_cancel):
    """One system bus connection, no subprocess per poll. Only missing ABI permits fallback."""
    library = "/usr/lib/aarch64-linux-gnu/libsystemd.so.0"
    try:
        import ctypes as c
        systemd = c.CDLL(library)
        ptr, string = c.c_void_p, c.c_char_p

        def api(name, result, *arguments):
            fn = getattr(systemd, "sd_bus_" + name)
            fn.argtypes, fn.restype = arguments, result
            return fn

        connect = api("open_system", c.c_int, c.POINTER(ptr))
        ready = api("is_ready", c.c_int, ptr)
        process = api("process", c.c_int, ptr, c.POINTER(ptr))
        wait = api("wait", c.c_int, ptr, c.c_uint64)
        close = api("close", None, ptr)
        release = api("unref", ptr, ptr)
        set_timeout = api("set_method_call_timeout", c.c_int, ptr, c.c_uint64)
        get = api("get_property", c.c_int, ptr, string, string, string, string, ptr, c.POINTER(ptr), string)
        unref = api("message_unref", ptr, ptr)
        array = api("message_read_array", c.c_int, ptr, c.c_char, c.POINTER(ptr), c.POINTER(c.c_size_t))
        basic = api("message_read_basic", c.c_int, ptr, c.c_char, c.POINTER(string))
    except (ModuleNotFoundError, AttributeError):
        return NotImplemented
    except OSError as error:
        # dlopen may omit errno. Verify actual absence instead of retrying access or resource errors.
        if error.errno == errno.ENOENT:
            return NotImplemented
        if error.errno is None:
            try:
                os.stat(library)
            except FileNotFoundError:
                return NotImplemented
            except OSError:
                pass
        raise Failure("command-failed") from None
    except (ImportError, MemoryError):
        raise Failure("command-failed") from None

    bus = ptr()
    unit = UNITS["code-server"][0].replace("-", "_2d").replace(".", "_2e")
    path = ("/org/freedesktop/systemd1/unit/" + unit).encode("ascii")

    def check(rc):
        if time.monotonic() >= deadline or rc == -errno.ETIMEDOUT:
            raise Failure("command-timeout")
        if rc < 0:
            raise Failure("command-failed")
        return rc

    def remaining_us():
        check_cancel()
        remaining = int((deadline - time.monotonic()) * 1_000_000)
        if remaining <= 0:
            raise Failure("command-timeout")
        return remaining

    def read(key, signature):
        check(set_timeout(bus, remaining_us()))
        message = ptr()
        try:
            check(get(bus, b"org.freedesktop.systemd1", path, b"org.freedesktop.systemd1.Unit",
                      key, None, c.byref(message), signature))
            if not message:
                raise Failure("service-not-active")
            if signature == b"s":
                value = string()
                if basic(message, b"s", c.byref(value)) <= 0 or not value.value:
                    raise Failure("service-not-active")
                return value.value
            data, size = ptr(), c.c_size_t()
            if array(message, b"y", c.byref(data), c.byref(size)) <= 0 or size.value not in (0, 16):
                raise Failure("service-not-active")
            if size.value and not data:
                raise Failure("service-not-active")
            return c.string_at(data, size.value) if size.value else b""
        finally:
            if message:
                unref(message)

    try:
        remaining_us()
        check(connect(c.byref(bus)))
        if not bus:
            raise Failure("command-failed")
        # Method timeouts alone do not bound the initial authentication / Hello.
        while not check(ready(bus)):
            remaining_us()
            if not check(process(bus, None)):
                check(wait(bus, min(50_000, remaining_us())))
        # The unit may restart between two property reads on the same connection.
        before = read(b"InvocationID", b"ay")
        state = read(b"ActiveState", b"s")
        after = read(b"InvocationID", b"ay")
        check(0)
        if state != b"active":
            return None
        if before != after:
            raise Failure("restart-required")
        if not any(after):
            raise Failure("service-not-active")
        return after.hex()
    finally:
        if bus:
            close(bus)
            release(bus)


def atomic_json(path, value, sync=True):
    atomic_bytes(path, (json.dumps(value, sort_keys=True, separators=(",", ":")) + "\n").encode(), 0o600, sync=sync)


def atomic_bytes(path, value, mode=0o600, sync=True):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    temporary = path.parent / ("." + path.name + "." + os.urandom(8).hex())
    try:
        with temporary.open("xb") as output:
            os.chmod(temporary, mode)
            output.write(value)
            if sync:
                output.flush()
                os.fsync(output.fileno())
        os.replace(temporary, path)
        if sync and os.name == "posix":
            descriptor = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(descriptor)
            finally:
                os.close(descriptor)
    finally:
        temporary.unlink(missing_ok=True)


def read_json(path, default=None):
    try:
        # A single opened descriptor sees one atomic publication, never a stat/read race.
        with path.open("rb") as source:
            if os.fstat(source.fileno()).st_size > MAX_OUTPUT:
                raise Failure("oversized-state")
            data = source.read(MAX_OUTPUT + 1)
        if len(data) > MAX_OUTPUT:
            raise Failure("oversized-state")
        return json.loads(data.decode("utf-8"))
    except FileNotFoundError:
        return default
    except (ValueError, UnicodeError):
        raise Failure("corrupt-state") from None


def process_identity(pid):
    if not isinstance(pid, int) or pid <= 0:
        return None
    if os.name == "nt":
        import ctypes
        kernel = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel.OpenProcess.restype = ctypes.c_void_p
        handle = kernel.OpenProcess(0x1000, False, pid)
        if not handle:
            return None
        try:
            code = ctypes.c_ulong()
            if not kernel.GetExitCodeProcess(ctypes.c_void_p(handle), ctypes.byref(code)) or code.value != 259:
                return None
            return str(pid)
        finally:
            kernel.CloseHandle(ctypes.c_void_p(handle))
    try:
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        fields = Path("/proc", str(pid), "stat").read_text().rsplit(")", 1)[1].split()
        if fields[0] == "Z":
            return None
        return boot + ":" + fields[19]
    except (OSError, IndexError):
        return None


def _version_ge(version_str, req_major, req_minor):
    if not isinstance(version_str, str) or not version_str.strip():
        return False
    parts = version_str.strip().split(".")
    try:
        major = int(parts[0])
        minor = int(parts[1]) if len(parts) > 1 else 0
    except ValueError:
        return False
    return (major, minor) >= (req_major, req_minor)


def _is_cpu_renderer_token(value):
    if not isinstance(value, str) or not value:
        return False
    lowered = value.strip().lower()
    if lowered == "cpu":
        return True
    return any(
        token in lowered
        for token in (
            "lavapipe", "llvmpipe", "softpipe", "swrast", "swiftshader",
            "lvp_icd", "libvulkan_lvp", "software", "physical_device_type_cpu",
        )
    )


class Controller:
    def __init__(self, options):
        self.root = Path(options.test_root).resolve() if options.test_root else Path("/")
        self.testing = bool(options.test_root)
        self.runner = options.test_runner
        self.job = None
        self.profile = options.profile
        self.options = options
        if self.testing:
            if not self.runner or not (self.root / ".orchestella-profile-test-root").is_file():
                raise Failure("invalid-test-root")
        elif self.runner:
            raise Failure("invalid-test-root")
        elif os.geteuid() != 0:
            raise Failure("root-required")
        self.directory = self.path(STATE_DIR)
        self.fixture = read_json(self.root / "fixture.json", {}) if self.testing else {}

    def path(self, guest):
        path = self.root / guest.lstrip("/") if self.testing else Path(guest)
        if self.testing and not path.resolve().is_relative_to(self.root):
            raise Failure("path-escape")
        return path

    def initial(self):
        return {"version": 1, "profile": self.profile, "state": "planned", "installed": False,
                "reason": "none", "phase": "none", "generation": "none", "job_id": "none",
                "capture": "unverified", "protocols": "unverified", "health": "unverified",
                "container_info": "unverified", "container_run": "unverified",
                "docker_cli": "unverified", "docker_daemon": "unverified",
                "docker_seccomp": "unverified", "docker_storage": "unverified", "docker_cgroup": "unverified",
                # DW-08: audio closure reported separately from the display chain; the
                # desktop never inherits an audio failure as its own reason.
                "audio_relay": "unverified", "audio_relay_reason": "none",
                "renderer": "pixman" if self.profile == "desktop-labwc" else "none",
                "compositor_renderer": "pixman" if self.profile == "desktop-labwc" else "none",
                "gl_version": "",
                "vk_api_version": "",
                "hardware_accelerated": False,
                "fallback_reason": "",
                "compositor_fallback_reason": "",
                "blender_gl43_supported": False,
                "blender_vk12_supported": False,
                "transport": "cpu-copy-rfb" if self.profile == "desktop-labwc" else "none",
                "units_version": 0, "updated_at": 0}

    def state(self):
        path = self.directory / (self.profile + ".json")
        if path.is_symlink() or path.exists() and not self.testing and (path.stat().st_uid != 0 or path.stat().st_mode & 0o077):
            raise Failure("unsafe-state")
        state = read_json(path, self.initial())
        if not isinstance(state, dict) or state.get("state") not in STATES or state.get("profile") != self.profile or not isinstance(state.get("installed"), bool):
            raise Failure("corrupt-state")
        return {**self.initial(), **state}

    def boot_id(self):
        return self.fixture.get("boot_id", "synthetic-boot") if self.testing else Path("/proc/sys/kernel/random/boot_id").read_text().strip()

    def save(self, **changes):
        return self._save(changes)

    def _save(self, changes, require_idle_job=False):
        changes = dict(changes)
        changes["state_boot"] = self.boot_id()
        if changes.get("state") in ("ready", "awaiting-frame"):
            changes["verified_boot"] = self.boot_id()
        with self.mutex():
            if require_idle_job and self.live_job(self.job_owner(allow_corrupt=True)):
                raise Failure("busy")
            state = self.state()
            state.update(changes)
            state["updated_at"] = int(time.time())
            atomic_json(self.directory / (self.profile + ".json"), state)
        return state

    @staticmethod
    def _reconcile_token(state):
        return (state.get("state"), state.get("phase"), state.get("reason"),
                state.get("generation"), state.get("job_id"), state.get("state_boot"))

    def _reconcile_if_unchanged(self, expected, **changes):
        with self.mutex():
            if self.live_job(self.job_owner(allow_corrupt=True)):
                return self.state()
            current = self.state()
            if self._reconcile_token(current) != expected:
                return current
            current.update(changes)
            current["state_boot"] = self.boot_id()
            current["updated_at"] = int(time.time())
            atomic_json(self.directory / (self.profile + ".json"), current)
            return current

    @contextmanager
    def mutex(self):
        self.directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        if self.directory.is_symlink() or not self.testing and (self.directory.stat().st_uid != 0 or stat.S_IMODE(self.directory.stat().st_mode) != 0o700):
            raise Failure("unsafe-state-directory")
        lock = self.directory / "command.lock"
        if lock.is_symlink():
            raise Failure("unsafe-state-directory")
        for attempt in range(40):
            try:
                lock.mkdir(mode=0o700)
                try:
                    atomic_json(lock / "owner.json", {"pid": os.getpid(), "identity": process_identity(os.getpid())}, sync=False)
                except BaseException:
                    # Only the lock this call just created; owner I/O failed before yield.
                    (lock / "owner.json").unlink(missing_ok=True)
                    lock.rmdir()
                    raise
                break
            except FileExistsError:
                try:
                    # A concurrent status poll can release the directory between
                    # exists() and is_dir(). Inspect one non-following snapshot.
                    pre_stat = lock.lstat()
                    if not stat.S_ISDIR(pre_stat.st_mode):
                        raise Failure("unsafe-state-directory")
                    owner = read_json(lock / "owner.json", {})
                except FileNotFoundError:
                    continue
                except Failure as error:
                    if error.reason in ("corrupt-state", "oversized-state"):
                        owner = {}
                    else:
                        raise
                stale = owner.get("pid") and process_identity(owner["pid"]) != owner.get("identity")
                if not owner:
                    stale = time.time() - pre_stat.st_mtime > 30
                if stale:
                    try:
                        # Re-verify lock directory identity before removing so another waiter's fresh lock is untouched.
                        cur_stat = lock.lstat()
                        if (cur_stat.st_dev, cur_stat.st_ino) == (pre_stat.st_dev, pre_stat.st_ino):
                            self._remove_lock_dir(lock)
                    except OSError:
                        pass
                time.sleep(0.025)
        else:
            raise Failure("busy")
        try:
            yield
        finally:
            (lock / "owner.json").unlink(missing_ok=True)
            lock.rmdir()

    def provision_state(self):
        path = self.path("/var/lib/orchestella/provision/state")
        values = {}
        if path.is_file() and not path.is_symlink() and path.stat().st_size <= 4096:
            for line in path.read_text(encoding="utf-8").splitlines():
                if "=" in line:
                    key, value = line.split("=", 1)
                    values[key] = value
        return values

    def is_uml_runtime(self):
        return self.provision_state().get("runtime") == "uml"

    def distro(self):
        try:
            lines = self.path("/etc/os-release").read_text(encoding="utf-8").splitlines()
        except OSError:
            raise Failure("unknown-distro") from None
        values = {}
        for line in lines:
            if "=" in line:
                key, value = line.split("=", 1)
                values[key] = value.strip().strip('"')
        arch = self.fixture.get("arch")
        if arch is None:
            import platform
            arch = platform.machine()
        if arch not in ("aarch64", "arm64"):
            raise Failure("unsupported-architecture")
        distro = (values.get("ID"), values.get("VERSION_ID"))
        if self.profile == "desktop-labwc" and self.is_uml_runtime():
            supported = (("debian", "13"), ("ubuntu", "24.04"))
        elif self.profile in ("desktop-labwc", "docker-cli", "docker-engine"):
            supported = (("debian", "13"),)
        else:
            supported = (("debian", "13"), ("ubuntu", "24.04"))
        if distro not in supported:
            raise Failure("unsupported-distro")
        return {"distro": distro[0], "distro_version": distro[1], "architecture": "arm64"}

    def public(self, state=None):
        result = dict(state or self.state())
        if self.profile == "desktop-labwc" and result["state"] in ("awaiting-frame", "ready"):
            # Observe PulseAudio on demand. Its startup and retries are owned by
            # systemd, and this passive check never waits for the endpoint.
            if result["audio_relay_reason"] in ("none", "audio-endpoint-timeout"):
                try:
                    listening = self.listener_present("127.0.0.1", 9104)
                except (Failure, OSError):
                    listening = False
                result["audio_relay"] = "verified" if listening else "unverified"
                result["audio_relay_reason"] = "none" if listening else "audio-endpoint-unavailable"
        for key in ("pid", "process_identity", "operation", "config_sha256", "code_invocation", "resize_width", "resize_height", "resize_scale", "state_boot"):
            result.pop(key, None)
        verified = (result["state"] in ("awaiting-frame", "ready") and result.get("generation") == result.get("capture_generation") and result["capture"] == "verified" and result["protocols"] == "verified")
        result["input"] = {"keyboard": verified, "unicodeText": verified, "pointer": verified}
        result["exposed"] = result.get("guest_relay", False) is True
        result["job_active"] = bool(self.live_job(self.job_owner()))
        result["job_active_verified"] = True
        result["authenticationConfigured"] = (self.profile == "code-server" and result["state"] in ("ready", "starting") and result["health"] == "authenticated-http" and result.get("authenticationConfigured", False))
        return result

    def inputs(self):
        path = self.root / "inputs.json" if self.testing and (self.root / "inputs.json").exists() else Path(__file__).with_name("inputs.json")
        if not self.testing and (path.is_symlink() or path.stat().st_uid != 0 or path.stat().st_mode & 0o022):
            raise Failure("unsafe-input-lock")
        value = read_json(path)
        if not isinstance(value, dict) or value.get("schema") != 1 or not isinstance(value.get("units_version"), int) or not 1 <= value["units_version"] <= 10000:
            raise Failure("invalid-input-lock")
        return value

    def check_cancel(self):
        if self.job and (self.directory / (self.job + ".cancel")).exists():
            raise Cancelled()

    def run(self, args, timeout=30, required=True, reason="command-failed", cancellable=True,
            user=None, group=None, extra_env=None, merge_stderr=True):
        if cancellable:
            self.check_cancel()
        command = [sys.executable, "-B", self.runner, str(self.root), *args] if self.testing else args
        env = {**os.environ, "LC_ALL": "C", "DEBIAN_FRONTEND": "noninteractive", "PYTHONDONTWRITEBYTECODE": "1"}
        if extra_env:
            env.update(extra_env)
        popen_kwargs = {}
        if not self.testing and user is not None:
            popen_kwargs["user"] = user
            popen_kwargs["group"] = group
            popen_kwargs["extra_groups"] = []
        stderr_target = subprocess.STDOUT if merge_stderr else subprocess.DEVNULL
        process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=stderr_target,
                                   start_new_session=True, env=env, **popen_kwargs)
        tail = bytearray()
        deadline = time.monotonic() + timeout
        descriptor = process.stdout.fileno()
        eof = False
        try:
            os.set_blocking(descriptor, False)
            # Completion includes pipe EOF. An exited leader may leave descendants holding stdout.
            while process.poll() is None or not eof:
                if cancellable:
                    self.check_cancel()
                if time.monotonic() >= deadline:
                    raise Failure("command-timeout")
                if not eof:
                    try:
                        chunk = os.read(descriptor, 4096)
                    except BlockingIOError:
                        chunk = None
                    if chunk == b"":
                        eof = True
                    elif chunk:
                        tail.extend(chunk)
                        if len(tail) > MAX_OUTPUT:
                            del tail[:-MAX_OUTPUT]
                        continue
                if not eof and os.name == "posix":
                    import select
                    select.select([descriptor], [], [], 0.025)
                else:
                    time.sleep(0.005 if eof else 0.025)
        except BaseException:
            self.terminate(process)
            raise
        finally:
            # No reader thread owns this buffer lock, so closing cannot wait for descendant EOF.
            process.stdout.close()
        output = bytes(tail).decode("utf-8", "replace")
        if process.returncode and required:
            lowered = output.lower()
            if any(word in lowered for word in ("no_pubkey", "not signed", "signature", "unauthenticated", "badsig")):
                reason = "package-signature-failed"
            elif "no space left" in lowered:
                reason = "disk-full"
            elif "unable to locate package" in lowered or "no installation candidate" in lowered:
                reason = "packages-unavailable"
            raise Failure(reason)
        return process.returncode, output

    @staticmethod
    def terminate(process):
        # start_new_session pins the group to this Popen PID even after its leader exits.
        if os.name == "posix":
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
        elif process.poll() is None:
            process.terminate()
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            if os.name != "posix":
                process.kill()
        if os.name == "posix":
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        process.wait(timeout=1)

    @property
    def username(self):
        if hasattr(self, "_username"):
            return self._username
        marker = self.root / IDENTITY_FILE.lstrip("/") if self.testing else Path(IDENTITY_FILE)
        try:
            if self.testing and os.name != "posix":
                descriptor = os.open(marker, os.O_RDONLY)
            else:
                flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
                parent = os.open(self.path("/etc"), flags)
                try:
                    for name in ("orchestella", "instance-user"):
                        info = os.fstat(parent)
                        if not self.testing and (info.st_uid != 0 or info.st_mode & 0o022):
                            raise Failure("unsafe-instance-identity")
                        if name == "instance-user":
                            descriptor = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=parent)
                        else:
                            child = os.open(name, flags, dir_fd=parent)
                            os.close(parent)
                            parent = child
                finally:
                    os.close(parent)
        except FileNotFoundError:
            raise Failure("ordinary-user-action-required") from None
        except OSError:
            raise Failure("unsafe-instance-identity") from None
        try:
            info = os.fstat(descriptor)
            # A sentinel-marked synthetic root may model POSIX modes on a Windows mount.
            mode = self.fixture.get("identity_mode", stat.S_IMODE(info.st_mode)) if self.testing else stat.S_IMODE(info.st_mode)
            if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 2 <= info.st_size <= 17 or mode != 0o600 or not self.testing and info.st_uid != 0:
                raise Failure("unsafe-instance-identity")
            contents = bytearray()
            while len(contents) <= 17:
                chunk = os.read(descriptor, 18 - len(contents))
                if not chunk:
                    break
                contents.extend(chunk)
            if len(contents) != info.st_size:
                raise Failure("unsafe-instance-identity")
            name = contents.decode("ascii")
        except UnicodeError:
            raise Failure("unsafe-instance-identity") from None
        finally:
            os.close(descriptor)
        if not re.fullmatch(r"[a-z_][a-z0-9_-]{1,15}\n?", name):
            raise Failure("unsafe-instance-identity")
        name = name.removesuffix("\n")
        if name == "root":
            raise Failure("ordinary-user-action-required")
        self._username = name
        return name

    @property
    def home(self):
        return "/home/" + self.username

    def _provision_uml_account(self, name):
        self.run(["useradd", "-m", "-s", "/bin/bash", name], reason="ordinary-user-provision-failed")
        if self.testing:
            passwd = self.path("/etc/passwd")
            entries = passwd.read_text(encoding="utf-8").splitlines() if passwd.exists() else []
            if not any(entry.startswith(name + ":") for entry in entries):
                home_dir = "/home/" + name
                entries.append(":".join((name, "x", "1000", "1000", "", home_dir, "/bin/bash")))
                passwd.write_text("\n".join(entries) + "\n", encoding="utf-8", newline="\n")
                self.path(home_dir).mkdir(parents=True, exist_ok=True)

    def user(self, create=False):
        # Account creation belongs to baseline provisioning on QEMU/AVF; on UML
        # configure() idempotently provisions the default ordinary account if absent.
        if not self.testing and hasattr(self, "_user_ids"):
            return self._user_ids
        if create and self.is_uml_runtime():
            marker = self.path(IDENTITY_FILE)
            if not marker.exists() and not marker.is_symlink():
                default_name = "orchestella"
                exists = False
                if self.testing:
                    entries = self.path("/etc/passwd").read_text().splitlines() if self.path("/etc/passwd").exists() else []
                    exists = any(entry.startswith(default_name + ":") for entry in entries)
                else:
                    import pwd
                    try:
                        pwd.getpwnam(default_name)
                        exists = True
                    except KeyError:
                        exists = False
                if not exists:
                    self._provision_uml_account(default_name)
                marker.parent.mkdir(parents=True, exist_ok=True, mode=0o755)
                if not self.testing:
                    os.chmod(marker.parent, 0o755)
                atomic_bytes(marker, (default_name + "\n").encode("ascii"), 0o600)
                if hasattr(self, "_username"):
                    delattr(self, "_username")
        name = self.username
        if self.testing:
            entries = self.path("/etc/passwd").read_text().splitlines() if self.path("/etc/passwd").exists() else []
            entry = next((entry.split(":") for entry in entries if entry.startswith(name + ":")), None)
            if entry is None and create and self.is_uml_runtime():
                self._provision_uml_account(name)
                entries = self.path("/etc/passwd").read_text().splitlines() if self.path("/etc/passwd").exists() else []
                entry = next((entry.split(":") for entry in entries if entry.startswith(name + ":")), None)
            if entry is None:
                raise Failure("ordinary-user-missing")
            if len(entry) != 7:
                raise Failure("unsafe-ordinary-user")
            uid, gid, home, shell = int(entry[2]), int(entry[3]), entry[5], entry[6]
        else:
            import pwd
            try:
                entry = pwd.getpwnam(name)
            except KeyError:
                if create and self.is_uml_runtime():
                    self._provision_uml_account(name)
                    try:
                        entry = pwd.getpwnam(name)
                    except KeyError:
                        raise Failure("ordinary-user-missing") from None
                else:
                    raise Failure("ordinary-user-missing") from None
            uid, gid, home, shell = entry.pw_uid, entry.pw_gid, entry.pw_dir, entry.pw_shell
        groups = self.fixture.get("groups", [gid]) if self.testing else os.getgrouplist(name, gid)
        if uid < 1000 or uid == 65534 or gid <= 0 or gid == 65534 or 0 in groups or home != self.home or shell not in ("/bin/bash", "/bin/sh", "/usr/bin/bash"):
            raise Failure("unsafe-ordinary-user")
        if not self.testing:
            self._user_ids = (uid, gid)
        return uid, gid

    def private_dir(self, guest, uid=0, gid=0):
        directory = self.path(guest)
        if directory.is_symlink():
            raise Failure("unsafe-directory")
        if not directory.exists():
            if guest.startswith(self.home + "/") and not directory.parent.exists():
                self.private_dir(str(PurePosixPath(guest).parent), uid, gid)
            directory.mkdir(parents=True, mode=0o700)
            if not self.testing:
                os.chown(directory, uid, gid)
        if not self.testing:
            info = directory.stat()
            if info.st_uid != uid or stat.S_IMODE(info.st_mode) != 0o700:
                raise Failure("unsafe-directory")
        return directory

    def config(self, guest, content):
        uid, gid = self.user()
        file = self.path(guest)
        if file.is_symlink():
            raise Failure("unsafe-config")
        if file.exists():
            return
        self.private_dir(str(PurePosixPath(guest).parent), uid, gid)
        try:
            descriptor = os.open(file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        except FileExistsError:
            return
        with os.fdopen(descriptor, "wb") as output:
            output.write(content.encode())
            output.flush()
            os.fsync(output.fileno())
        if not self.testing:
            os.chown(file, uid, gid)

    def runtime(self):
        uid, gid = self.user()
        self.run(["systemctl", "start", "user-runtime-dir@%d.service" % uid], reason="runtime-dir-failed")
        runtime = self.path("/run/user/%d" % uid)
        if not runtime.exists() or runtime.is_symlink():
            raise Failure("unsafe-runtime-dir")
        if not self.testing and (runtime.stat().st_uid != uid or stat.S_IMODE(runtime.stat().st_mode) != 0o700):
            raise Failure("unsafe-runtime-dir")
        self.private_dir("/run/user/%d/orchestella" % uid, uid, gid)
        return uid

    def display_name(self):
        uid, _ = self.user()
        marker = self.path("/run/user/%d/orchestella/desktop-clients.json" % uid)
        if marker.is_symlink() or not marker.is_file():
            raise Failure("desktop-session-unavailable")
        display = read_json(marker, {}).get("display", "")
        if not isinstance(display, str) or not re.fullmatch(r"wayland-[0-9]+", display):
            raise Failure("desktop-session-unavailable")
        return display

    def as_user(self, args, timeout=30, required=True, reason="runtime-probe-failed"):
        uid, gid = self.user()
        display = self.display_name() if self.profile == "desktop-labwc" else "wayland-0"
        user_env = {
            "HOME": self.home,
            "XDG_RUNTIME_DIR": "/run/user/%d" % uid,
            "WAYLAND_DISPLAY": display,
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/%d/bus" % uid,
        }
        if not self.testing:
            return self.run(list(args), timeout, required, reason, user=uid, group=gid, extra_env=user_env)
        return self.run(["runuser", "--user", self.username, "--", "env",
                         *(f"{k}={v}" for k, v in user_env.items()), *args], timeout, required, reason)

    def installed_packages(self):
        versions = {}
        for package in PACKAGES[self.profile]:
            rc, output = self.run(["dpkg-query", "-W", "-f=${Status}\\t${Version}\\n", package], timeout=5, required=False)
            if rc or not output.startswith("install ok installed\t"):
                raise Failure("dependency-missing")
            versions[package] = output.split("\t", 1)[1].strip()
        if self.profile == "docker-cli":
            self.run(["dpkg", "--compare-versions", versions["docker-cli"], "ge", "26.1.5"], reason="package-version-unsupported")
        if self.profile == "docker-engine":
            for package, minimum in self.inputs()["docker_engine"]["minimum_versions"].items():
                self.run(["dpkg", "--compare-versions", versions[package], "ge", minimum], reason="package-version-unsupported")
        if self.profile == "desktop-labwc":
            desktop = self.inputs()["desktop"]
            distro_info = self.distro()
            distro_key = f"{distro_info['distro']}-{distro_info['distro_version']}"
            minimums = desktop.get("minimum_versions_by_distro", {}).get(
                distro_key, desktop["minimum_versions"]
            )
            for package, minimum in minimums.items():
                self.run(["dpkg", "--compare-versions", versions[package], "ge", minimum], reason="package-version-unsupported")
        return versions

    def ensure_disk(self):
        minimum = {"desktop-labwc": 700 << 20, "podman": 600 << 20, "code-server": 1800 << 20, "docker-cli": 400 << 20, "docker-engine": 1500 << 20}[self.profile]
        if self.testing and "free_bytes" in self.fixture:
            free = self.fixture["free_bytes"]
        else:
            import shutil
            free = shutil.disk_usage(self.root if self.testing else "/").free
        if free < minimum:
            raise Failure("disk-full")

    def wait_baseline(self):
        self.save(phase="waiting-for-base", reason="base-not-ready")
        deadline = time.monotonic() + (self.fixture.get("base_wait_seconds", 2) if self.testing else 600)
        while time.monotonic() < deadline:
            self.check_cancel()
            values = self.provision_state()
            if values.get("status") == "failed":
                raise Failure("base-provision-failed")
            comm = self.path("/proc/1/comm")
            if values.get("version") == "2" and values.get("status") == "ready" and comm.is_file() and comm.read_text().strip() == "systemd" and not self.path("/run/orchestella-provision.lock").exists():
                required_units = ("dbus.service", "orchestella-guest-agent.service") if values.get("runtime") == "uml" else ("dbus.service", "ssh.service")
                for unit in required_units:
                    self.run(["systemctl", "is-active", "--quiet", unit], timeout=2, reason="base-service-unavailable")
                self.save(reason="none")
                return
            time.sleep(0.1)
        raise Failure("base-wait-timeout")

    def signed_packages(self):
        for directory in ("/etc/apt/sources.list", "/etc/apt/sources.list.d"):
            path = self.path(directory)
            files = [path] if path.is_file() else list(path.glob("*.list")) + list(path.glob("*.sources")) if path.is_dir() else []
            for file in files:
                if file.is_symlink():
                    raise Failure("unsafe-package-source")
                text = file.read_text().lower()
                if re.search(r"(?:trusted|allow-insecure|allow-weak|allow-downgrade-to-insecure)\s*(?:=|:)\s*(?:yes|true|1)", text):
                    raise Failure("unsafe-package-source")
        options = ["-o", "DPkg::Lock::Timeout=30", "-o", "Acquire::Retries=0", "-o", "Acquire::AllowInsecureRepositories=false", "-o", "Acquire::AllowDowngradeToInsecureRepositories=false",
                   "-o", "APT::Get::AllowUnauthenticated=false", "-o", "APT::Update::Error-Mode=any"]
        self.save(phase="package-index")
        self.run(["apt-get", "update", *options], timeout=300, reason="package-index-failed")
        self.save(phase="packages")
        rc, audit = self.run(["dpkg", "--audit"], timeout=10, required=False)
        if rc or audit.strip():
            self.run(["dpkg", "--configure", "--pending"], timeout=600, reason="package-recovery-failed")
        self.run(["apt-get", "--yes", "--no-install-recommends", *options, "install", *PACKAGES[self.profile]], timeout=1800, reason="package-install-failed")
        # W02·04: persist the verified package versions so the App feature card can
        # render the exact runtime versions alongside the session state.
        self.save(versions=self.installed_packages())

    def unit(self, name, content):
        path = self.path("/etc/systemd/system/" + name)
        prefix = "# Orchestella owned unit schema="
        if path.is_symlink() or (path.exists() and not path.read_text().startswith(prefix)):
            raise Failure("unit-collision")
        version = self.inputs()["units_version"]
        atomic_bytes(path, (prefix + str(version) + "\n" + content).encode(), 0o644)

    def user_unit(self, name, content):
        # DW-03: persistent user unit under ~/.config/systemd/user, owned by the
        # ordinary user; the user manager reads it across sessions and reboots.
        uid, gid = self.user()
        path = self.private_dir(self.home + "/.config/systemd/user", uid, gid) / name
        prefix = "# Orchestella owned unit schema="
        if path.is_symlink() or (path.exists() and not path.read_text().startswith(prefix)):
            raise Failure("unit-collision")
        version = self.inputs()["units_version"]
        atomic_bytes(path, (prefix + str(version) + "\n" + content).encode(), 0o600)
        if not self.testing:
            os.chown(path, uid, gid)

    def user_service_body(self, executable, extra="", dependency="", restart=False):
        # User-manager units always run as the owning user: no User=/Group= lines,
        # and the system dbus.service/user-runtime-dir@ ordering targets do not exist there.
        return ("[Unit]\nDescription=Orchestella optional guest feature\n" + dependency +
                "[Service]\nType=simple\n" +
                "Environment=HOME=%s\nEnvironment=XDG_RUNTIME_DIR=/run/user/%d\n" % (self.home, self.user()[0]) +
                "UMask=0077\n" + extra +
                "ExecStart=" + executable + ("\nRestart=always\nRestartSec=2\n" if restart else "\nRestart=no\n") + "KillMode=control-group\nTimeoutStopSec=5\nStandardOutput=null\nStandardError=null\n")

    def enable_linger(self):
        # DW-03: without linger logind tears the user manager down with the start
        # session and the persistent user units die with it. Honest failure: there
        # is no silent degradation, a desktop without linger is never installed.
        self.run(["loginctl", "enable-linger", self.username], timeout=15, reason="linger-enable-failed")
        _, proof = self.run(["loginctl", "show-user", self.username, "--property=Linger"], timeout=15, reason="linger-enable-failed")
        if proof.strip() != "Linger=yes":
            raise Failure("linger-enable-failed")

    def user_systemctl(self, args, timeout=30, required=True, reason="command-failed", cancellable=True,
                       merge_stderr=True):
        uid, gid = self.user()
        user_env = {
            "HOME": self.home,
            "XDG_RUNTIME_DIR": "/run/user/%d" % uid,
            "DBUS_SESSION_BUS_ADDRESS": "unix:path=/run/user/%d/bus" % uid,
        }
        if not self.testing:
            return self.run(["systemctl", "--user", *args], timeout, required, reason, cancellable,
                            user=uid, group=gid, extra_env=user_env, merge_stderr=merge_stderr)
        return self.run(["runuser", "--user", self.username, "--", "env",
                         *(f"{k}={v}" for k, v in user_env.items()), "systemctl", "--user", *args],
                        timeout, required, reason, cancellable, merge_stderr=merge_stderr)

    def desktop_units_active(self, timeout=0.6):
        _, out_user = self.user_systemctl(["is-active", *DESKTOP_USER_UNITS], timeout=timeout, required=False,
                                          merge_stderr=False)
        lines = [line.strip() for line in out_user.splitlines() if line.strip()]
        user_states = [i < len(lines) and lines[i] == "active" for i in range(len(DESKTOP_USER_UNITS))]
        rc_sys, _ = self.run(["systemctl", "is-active", "--quiet", UNITS["desktop-labwc"][2]],
                             timeout=timeout, required=False)
        return [*user_states, rc_sys == 0]

    def units_active(self, profile, timeout=0.6):
        if profile == "desktop-labwc" and not self.testing:
            return self.desktop_units_active(timeout=timeout)
        if profile == "docker-engine" and self.options.action == "status":
            # One process inside the guest-agent's short read deadline. The
            # exit code alone means *any* match, not that both units are up.
            units = UNITS[profile]
            rc, output = self.run(["systemctl", "is-active", *units], timeout=timeout,
                                  required=False, merge_stderr=False)
            lines = output.splitlines()
            active = [line == "active" for line in lines]
            known = {"active", "inactive", "failed", "activating", "deactivating", "maintenance"}
            if (len(lines) != len(units) or not known.issuperset(lines)
                    or rc not in (0, 3) or (rc == 0) != any(active)):
                # Don't persist an untrustworthy response as a service change.
                raise Failure("command-failed")
            return active
        count = 3 if profile == "desktop-labwc" else (1 if profile == "code-server" else len(UNITS[profile]))
        return [self.unit_ctl(["is-active", "--quiet", unit], timeout=timeout, required=False)[0] == 0
                for unit in UNITS[profile][:count]]

    def unit_ctl(self, args, timeout=30, required=True, reason="command-failed", cancellable=True):
        # Route every unit operation to the manager that owns the unit named by the
        # final argument: desktop-labwc compositor/wayvnc/pulseaudio to the persistent
        # user manager (DW-03/W4-03), the relays and all code-server units to the system one.
        if self.profile == "desktop-labwc" and args and args[-1] in (*DESKTOP_USER_UNITS, DESKTOP_AUDIO_USER_UNIT):
            return self.user_systemctl(args, timeout, required, reason, cancellable)
        return self.run(["systemctl", *args], timeout, required, reason, cancellable)

    def user_reload(self):
        # enable-linger starts the user manager asynchronously; reload once it answers.
        deadline = time.monotonic() + 15
        while True:
            self.check_cancel()
            if not self.user_systemctl(["daemon-reload"], timeout=5, required=False)[0]:
                return
            if time.monotonic() >= deadline:
                raise Failure("unit-reload-failed")
            time.sleep(0.1)

    def retire_desktop_system_units(self):
        # DW-03 migration: compositor/wayvnc moved to the user manager, so stale
        # root-manager copies from an earlier schema are stopped and retired before
        # the user units are written; otherwise both managers would race for the
        # same wayland/wayvnc sockets. Foreign unit files are never touched.
        removed = False
        for name in DESKTOP_USER_UNITS:
            path = self.path("/etc/systemd/system/" + name)
            if path.is_symlink() or not path.exists():
                continue
            if path.read_text().startswith("# Orchestella owned unit schema="):
                self.run(["systemctl", "stop", name], timeout=10, required=False, cancellable=False)
                path.unlink()
                removed = True
        if removed:
            self.run(["systemctl", "daemon-reload"], timeout=15, required=False, reason="unit-reload-failed")

    def service_body(self, executable, extra="", user=True, dependency="", restart=False):
        uid, gid = self.user()
        return ("[Unit]\nDescription=Orchestella optional guest feature\nAfter=dbus.service user-runtime-dir@%d.service\n" % uid + dependency +
                "[Service]\nType=simple\n" + (("User=%s\nGroup=%d\n" % (self.username, gid)) if user else "") +
                "Environment=HOME=%s\nEnvironment=XDG_RUNTIME_DIR=/run/user/%d\n" % (self.home, uid) +
                "UMask=0077\n" + extra +
                "ExecStart=" + executable + ("\nRestart=always\nRestartSec=2\n" if restart else "\nRestart=no\n") + "KillMode=control-group\nTimeoutStopSec=5\nStandardOutput=null\nStandardError=null\n")

    def desktop_audio_unit_body(self):
        # W4-03: run pulseaudio persistently (--exit-idle-time=-1) under the user manager
        # while conflicting with Debian's stock socket-activated pulseaudio.service/socket.
        return self.user_service_body(
            "/usr/bin/python3 -B /usr/local/lib/orchestella/feature-session.py pulseaudio",
            dependency="Conflicts=pulseaudio.socket pulseaudio.service\nAfter=pulseaudio.socket pulseaudio.service\nStartLimitIntervalSec=0\n",
            restart=True,
        )

    @staticmethod
    def _desktop_graphics_state_fields(graphics):
        return {
            "renderer": graphics["renderer"],
            "compositor_renderer": graphics["compositor_renderer"],
            "gl_version": graphics["gl_version"],
            "vk_api_version": graphics["vk_api_version"],
            "hardware_accelerated": bool(graphics["hardware_accelerated"]),
            "fallback_reason": graphics["fallback_reason"],
            "compositor_fallback_reason": graphics.get("compositor_fallback_reason", ""),
            "blender_gl43_supported": bool(graphics["blender_gl43_supported"]),
            "blender_vk12_supported": bool(graphics["blender_vk12_supported"]),
        }

    def _read_gpu_port(self):
        port_file = self.path("/run/orchestella/gpu.port")
        if port_file.is_file() and not port_file.is_symlink():
            try:
                raw = port_file.read_text(encoding="utf-8", errors="ignore").strip()
                if re.fullmatch(r"[1-9][0-9]{0,4}", raw):
                    port = int(raw)
                    if 1 <= port <= 65535:
                        return str(port)
            except OSError:
                pass
        return "65356"

    def _ensure_gpu_token_ownership(self, uid, gid):
        if self.testing:
            return
        token_path = self.path("/run/orchestella/gpu.token")
        if token_path.is_file() and not token_path.is_symlink():
            try:
                os.chown(token_path, uid, gid)
                os.chmod(token_path, 0o600)
            except OSError:
                pass

    def _sync_user_gpu_environment(self, graphics):
        if self.testing:
            return
        if graphics.get("hardware_accelerated") and graphics.get("vk_icd_filenames") and graphics.get("vk_host"):
            entries = [
                "GALLIUM_DRIVER=" + graphics["gallium_driver"],
                "VK_ICD_FILENAMES=" + graphics["vk_icd_filenames"],
                "ORCHESTELLA_VK_HOST=" + graphics["vk_host"],
                "ORCHESTELLA_VK_PORT=" + graphics["vk_port"],
                "ORCHESTELLA_VK_TOKEN_FILE=" + graphics["vk_token_file"],
            ]
            if graphics.get("vk_hostfs_dir"):
                entries.append("ORCHESTELLA_VK_HOSTFS_DIR=" + graphics["vk_hostfs_dir"])
            self.user_systemctl(["set-environment", *entries], timeout=5, required=False)
            if not graphics.get("vk_hostfs_dir"):
                self.user_systemctl(["unset-environment", "ORCHESTELLA_VK_HOSTFS_DIR"], timeout=5, required=False)
        else:
            self.user_systemctl(
                [
                    "unset-environment",
                    "VK_ICD_FILENAMES",
                    "ORCHESTELLA_VK_HOST",
                    "ORCHESTELLA_VK_PORT",
                    "ORCHESTELLA_VK_TOKEN_FILE",
                    "ORCHESTELLA_VK_HOSTFS_DIR",
                ],
                timeout=5,
                required=False,
            )

    def _software_desktop_graphics(self, fallback_reason, gl_version="", vk_api_version=""):
        return {
            "renderer": "pixman",
            "compositor_renderer": "pixman",
            "gallium_driver": "llvmpipe",
            "vk_icd_filenames": "",
            "vk_host": "",
            "vk_port": "",
            "vk_token_file": "",
            "vk_hostfs_dir": "",
            "gl_version": gl_version,
            "vk_api_version": vk_api_version,
            "hardware_accelerated": False,
            "fallback_reason": fallback_reason,
            "compositor_fallback_reason": "",
            "blender_gl43_supported": False,
            "blender_vk12_supported": False,
        }

    def _can_preserve_client_vulkan_remoting(self, uid, gid, graphics):
        vk_icd = str(graphics.get("vk_icd_filenames") or "").strip()
        if not vk_icd or not PurePosixPath(vk_icd).name.startswith("orchestella"):
            return False
        if self.path("/dev/dri/renderD128").exists() or self.path("/sys/class/drm/renderD128").is_dir():
            return False
        token_guest = str(graphics.get("vk_token_file") or "/run/orchestella/gpu.token").strip()
        if not token_guest:
            return False
        token_path = self.path(token_guest)
        try:
            if not token_path.is_file() or token_path.is_symlink() or token_path.stat().st_size <= 0:
                return False
        except OSError:
            return False

        vkinfo_bin = None
        for cand in ("/usr/bin/vulkaninfo", "/usr/local/bin/vulkaninfo"):
            if self.path(cand).is_file():
                vkinfo_bin = cand
                break
        if vkinfo_bin:
            vk_env = {
                "HOME": self.home,
                "XDG_RUNTIME_DIR": "/run/user/%d" % uid,
                "VK_ICD_FILENAMES": vk_icd,
                "GALLIUM_DRIVER": graphics.get("gallium_driver") or "zink",
                "ORCHESTELLA_VK_TOKEN_FILE": token_guest,
            }
            if graphics.get("vk_host"):
                vk_env["ORCHESTELLA_VK_HOST"] = graphics["vk_host"]
            if graphics.get("vk_port"):
                vk_env["ORCHESTELLA_VK_PORT"] = graphics["vk_port"]
            if graphics.get("vk_hostfs_dir"):
                vk_env["ORCHESTELLA_VK_HOSTFS_DIR"] = graphics["vk_hostfs_dir"]
            rc, out = self.run(
                [vkinfo_bin, "--summary"],
                timeout=10,
                required=False,
                user=uid,
                group=gid,
                extra_env=vk_env,
            )
            if rc != 0:
                return False
            dev_name_match = re.search(r"deviceName\s*=\s*([^\n]+)", out)
            dev_type_match = re.search(r"deviceType\s*=\s*([^\s\n]+)", out)
            dev_name = dev_name_match.group(1).strip() if dev_name_match else ""
            dev_type = dev_type_match.group(1).strip() if dev_type_match else ""
            if not dev_name or _is_cpu_renderer_token(dev_name) or _is_cpu_renderer_token(dev_type):
                return False
            return True

        probe_path = self.path("/run/orchestella/gpu.probe.json")
        if not probe_path.is_file() or probe_path.is_symlink():
            return False
        try:
            probe = read_json(probe_path)
        except Failure:
            return False
        if not isinstance(probe, dict):
            return False
        if probe.get("available") is False or probe.get("hardware_accelerated") is not True:
            return False
        tier = str(probe.get("tier") or probe.get("gpu_tier") or "").strip().lower()
        dev_type = str(probe.get("deviceType") or probe.get("device_type") or "")
        dev_name = str(probe.get("deviceName") or probe.get("device_name") or "")
        if _is_cpu_renderer_token(dev_type) or _is_cpu_renderer_token(dev_name) or tier in ("llvmpipe", "unavailable"):
            return False
        return True

    def _check_vulkan_icd_candidate(self, guest_path):
        icd_file = self.path(guest_path)
        if not icd_file.is_file() or icd_file.is_symlink():
            return None, False, False
        if _is_cpu_renderer_token(icd_file.name):
            return None, True, False
        try:
            payload = read_json(icd_file)
        except Failure:
            return None, False, True
        if not isinstance(payload, dict) or not isinstance(payload.get("ICD"), dict):
            return None, False, True
        lib_path = payload["ICD"].get("library_path", "")
        if not isinstance(lib_path, str) or not lib_path:
            return None, False, True
        if _is_cpu_renderer_token(lib_path):
            return None, True, False
        if lib_path.startswith("/"):
            if self.path(lib_path).is_file():
                return guest_path, False, False
        else:
            parent_guest = str(PurePosixPath(guest_path).parent)
            for search_dir in (parent_guest, "/usr/local/lib/orchestella", "/usr/local/lib", "/usr/lib/aarch64-linux-gnu", "/usr/lib"):
                if self.path(search_dir + "/" + lib_path).is_file():
                    return guest_path, False, False
        return None, False, True

    def probe_desktop_graphics(self):
        env = dict(os.environ)
        if self.testing and isinstance(self.fixture.get("gpu_env"), dict):
            env.update({str(k): str(v) for k, v in self.fixture["gpu_env"].items()})

        if (env.get("ORCHESTELLA_GPU_DISABLED") == "1"
                or env.get("DROIDLAYER_GPU_DISABLED") == "1"
                or env.get("VIRGL_FORCE_LLVMPIPE") == "1"):
            return self._software_desktop_graphics("disabled")

        cmdline_path = self.path("/proc/cmdline")
        if cmdline_path.is_file() and cmdline_path.stat().st_size < 4096:
            words = set(cmdline_path.read_text(encoding="utf-8", errors="ignore").split())
            if words.intersection(("orchestella.gpu=0", "droidlayer.gpu=0", "nomodeset")):
                return self._software_desktop_graphics("cmdline-disabled")

        probe = None
        if self.testing and isinstance(self.fixture.get("gpu_probe"), dict):
            probe = self.fixture["gpu_probe"]
        else:
            for candidate in ("/run/orchestella/gpu.probe.json", "/etc/orchestella/gpu.probe.json"):
                probe_file = self.path(candidate)
                if probe_file.is_file() and not probe_file.is_symlink():
                    try:
                        parsed = read_json(probe_file)
                        if isinstance(parsed, dict):
                            probe = parsed
                            break
                    except Failure:
                        probe = {"available": False, "tier": "unavailable"}
                        break

        cpu_vk_seen = False
        vk_broken = False
        vk_rejected = False
        tier = ""
        vk_api_version = ""
        gl_version = ""
        blender_gl43 = None
        blender_vk12 = None

        if isinstance(probe, dict):
            tier = str(probe.get("tier") or probe.get("gpu_tier") or "").strip().lower()
            dev_type = str(probe.get("deviceType") or probe.get("device_type") or "")
            dev_name = str(probe.get("deviceName") or probe.get("device_name") or "")
            vk_api_version = str(probe.get("deviceApiVersion") or probe.get("device_api_version") or probe.get("vk_api_version") or "").strip()
            gl_version = str(probe.get("gl_version") or probe.get("glVersion") or "").strip()
            if isinstance(probe.get("blender_gl43_supported"), bool):
                blender_gl43 = probe["blender_gl43_supported"]
            if isinstance(probe.get("blender_vk12_supported"), bool):
                blender_vk12 = probe["blender_vk12_supported"]
            if _is_cpu_renderer_token(dev_type) or _is_cpu_renderer_token(dev_name) or tier == "llvmpipe":
                cpu_vk_seen = True
                vk_rejected = True
            elif probe.get("available") is False or probe.get("hardware_accelerated") is False or tier == "unavailable":
                vk_broken = True
                vk_rejected = True

        selected_icd = ""
        if not vk_rejected:
            explicit_icd = env.get("ORCHESTELLA_VK_ICD_PATH", "").strip()
            candidates = []
            if explicit_icd:
                candidates.append(explicit_icd)
            else:
                for icd_dir in ("/etc/orchestella/vulkan", "/usr/share/vulkan/icd.d", "/etc/vulkan/icd.d"):
                    host_dir = self.path(icd_dir)
                    if not host_dir.is_dir():
                        continue
                    names = sorted(p.name for p in host_dir.iterdir() if p.is_file() and p.name.endswith(".json"))
                    preferred = [n for n in names if n == "orchestella_icd.json" or n.startswith("orchestella")]
                    others = [n for n in names if n not in preferred]
                    for name in (*preferred, *others):
                        candidates.append(icd_dir + "/" + name)
            for candidate in candidates:
                matched, saw_cpu, saw_broken = self._check_vulkan_icd_candidate(candidate)
                if saw_cpu:
                    cpu_vk_seen = True
                if saw_broken:
                    vk_broken = True
                if matched:
                    selected_icd = matched
                    break

        if selected_icd:
            is_tier2 = tier in ("basic-3d", "vulkan-gles3") or (
                tier not in ("vulkan-native-1.2", "vulkan-zink-gl43", "vulkan-zink")
                and (
                    (bool(gl_version) and not _version_ge(gl_version, 4, 3))
                    or (
                        bool(vk_api_version)
                        and not _version_ge(vk_api_version, 1, 2)
                        and not _version_ge(gl_version, 4, 3)
                    )
                )
            )
            if is_tier2:
                renderer = "vulkan-gles3"
                b_gl43 = False
                b_vk12 = False
            else:
                renderer = "vulkan-zink"
                b_gl43 = blender_gl43 if isinstance(blender_gl43, bool) else (
                    tier == "vulkan-zink-gl43" or _version_ge(gl_version, 4, 3)
                )
                b_vk12 = blender_vk12 if isinstance(blender_vk12, bool) else (
                    tier == "vulkan-native-1.2" or _version_ge(vk_api_version, 1, 2)
                )
            requested_wlr = env.get("ORCHESTELLA_WLR_RENDERER", "").strip().lower()
            if self.testing and not requested_wlr:
                requested_wlr = str(self.fixture.get("wlr_renderer", "")).strip().lower()
            compositor_renderer = "vulkan" if requested_wlr == "vulkan" else "gles2"
            is_orchestella_icd = PurePosixPath(selected_icd).name.startswith("orchestella")
            vk_host = "10.0.2.2" if is_orchestella_icd else ""
            vk_port = self._read_gpu_port() if is_orchestella_icd else ""
            vk_token_file = "/run/orchestella/gpu.token" if is_orchestella_icd else ""
            vk_hostfs_dir = (
                "/run/orchestella/gpu-hostfs"
                if (is_orchestella_icd and self.path("/run/orchestella/gpu-hostfs").is_dir())
                else ""
            )
            return {
                "renderer": renderer,
                "compositor_renderer": compositor_renderer,
                "gallium_driver": "zink",
                "vk_icd_filenames": selected_icd,
                "vk_host": vk_host,
                "vk_port": vk_port,
                "vk_token_file": vk_token_file,
                "vk_hostfs_dir": vk_hostfs_dir,
                "gl_version": gl_version,
                "vk_api_version": vk_api_version,
                "hardware_accelerated": True,
                "fallback_reason": "",
                "compositor_fallback_reason": "",
                "blender_gl43_supported": b_gl43,
                "blender_vk12_supported": b_vk12,
            }

        has_virgl = (
            self.path("/dev/dri/renderD128").exists()
            or self.path("/sys/class/drm/renderD128").is_dir()
        )
        if has_virgl:
            return {
                "renderer": "virgl",
                "compositor_renderer": "gles2",
                "gallium_driver": "virgl",
                "vk_icd_filenames": "",
                "vk_host": "",
                "vk_port": "",
                "vk_token_file": "",
                "vk_hostfs_dir": "",
                "gl_version": "",
                "vk_api_version": "",
                "hardware_accelerated": True,
                "fallback_reason": "",
                "compositor_fallback_reason": "",
                "blender_gl43_supported": False,
                "blender_vk12_supported": False,
            }

        reason = "cpu-vulkan-rejected" if cpu_vk_seen else ("vulkan-probe-failed" if vk_broken else "no-gpu-channel")
        return self._software_desktop_graphics(reason)

    def desktop_compositor_session_flag(self):
        if not self.testing:
            labwc_bin = Path("/usr/bin/labwc")
            if labwc_bin.is_file() and os.access(str(labwc_bin), os.X_OK):
                try:
                    proc = subprocess.run(
                        [str(labwc_bin), "--help"],
                        stdin=subprocess.DEVNULL,
                        stdout=subprocess.PIPE,
                        stderr=subprocess.STDOUT,
                        text=True,
                        errors="replace",
                        timeout=5,
                        check=False,
                    )
                    output = proc.stdout or ""
                    if re.search(r"(?:^|[\s,])(?:-S|--session)(?:[\s,=]|$)", output, re.M):
                        return "-S"
                    return "-s"
                except (OSError, subprocess.SubprocessError):
                    pass
        explicit = self.fixture.get("labwc_supports_session")
        if isinstance(explicit, bool):
            return "-S" if explicit else "-s"
        try:
            os_values = {}
            for line in self.path("/etc/os-release").read_text(encoding="utf-8").splitlines():
                if "=" in line:
                    k, v = line.split("=", 1)
                    os_values[k] = v.strip().strip('"')
            if os_values.get("ID") == "ubuntu" and os_values.get("VERSION_ID") == "24.04":
                return "-s"
        except OSError:
            pass
        return "-S"

    def desktop_blend_available(self):
        # Only the fixed, system-owned library staged for this UML boot. Never
        # preload a path from an ICD manifest, an environment or a QA launcher.
        if not self.is_uml_runtime():
            return False
        try:
            path = self.path(DESKTOP_DRIVER)
            info = path.lstat()
            return (stat.S_ISREG(info.st_mode) and info.st_nlink == 1
                    and (self.testing or info.st_uid == 0) and not info.st_mode & 0o022
                    and 0 < info.st_size <= 1048576
                    and b"ORCHESTELLA_DESKTOP_BLEND\x00" in path.read_bytes())
        except OSError:
            return False

    def desktop_compositor_unit_body(self, graphics):
        lines = [
            "Environment=WLR_BACKENDS=headless\n",
            # Debian labwc depends on Xwayland. Disable the lazy X server in
            # wlroots without removing packages from an existing instance.
            "UnsetEnvironment=DISPLAY XAUTHORITY\n",
            "Environment=WLR_XWAYLAND=/bin/false\n",
            "Environment=XDG_SESSION_TYPE=wayland GDK_BACKEND=wayland QT_QPA_PLATFORM=wayland\n",
            "Environment=SDL_VIDEODRIVER=wayland MOZ_ENABLE_WAYLAND=1\n",
            "Environment=WLR_RENDERER=%s\n" % graphics["compositor_renderer"],
            "Environment=WLR_HEADLESS_OUTPUTS=1\n",
            "Environment=GALLIUM_DRIVER=%s\n" % graphics["gallium_driver"],
        ]
        if self.is_uml_runtime():
            lines.append("Environment=ORCHESTELLA_DESKTOP_PANEL=1\n")
        if graphics.get("hardware_accelerated") and graphics.get("vk_icd_filenames"):
            lines.append("Environment=VK_ICD_FILENAMES=%s\n" % graphics["vk_icd_filenames"])
            if graphics.get("vk_host"):
                lines.append("Environment=ORCHESTELLA_VK_HOST=%s\n" % graphics["vk_host"])
                lines.append("Environment=ORCHESTELLA_VK_PORT=%s\n" % graphics["vk_port"])
                lines.append("Environment=ORCHESTELLA_VK_TOKEN_FILE=%s\n" % graphics["vk_token_file"])
                if graphics.get("vk_hostfs_dir"):
                    lines.append("Environment=ORCHESTELLA_VK_HOSTFS_DIR=%s\n" % graphics["vk_hostfs_dir"])
        flag = self.desktop_compositor_session_flag()
        launch = ""
        if graphics.get("desktop_blend"):
            launch = "/usr/bin/env ORCHESTELLA_DESKTOP_BLEND=1 LD_PRELOAD=" + DESKTOP_DRIVER + " "
        return self.user_service_body(
            "/usr/bin/dbus-run-session -- " + launch + "/usr/bin/labwc -C " + self.home
            + "/.config/labwc " + flag + " '/usr/bin/python3 -B /usr/local/lib/orchestella/feature-session.py desktop-apps'",
            "".join(lines),
        )

    def ensure_desktop_compositor_unit(self, graphics, reload_if_changed=False):
        body = self.desktop_compositor_unit_body(graphics)
        expected = "# Orchestella owned unit schema=%s\n%s" % (
            self.inputs()["units_version"],
            body,
        )
        unit_path = self.path(self.home + "/.config/systemd/user/" + UNITS["desktop-labwc"][0])
        if unit_path.is_file() and not unit_path.is_symlink() and unit_path.read_text(encoding="utf-8") == expected:
            return False
        self.user_unit(UNITS["desktop-labwc"][0], body)
        if reload_if_changed:
            self.user_reload()
        return True

    def payload_text(self, name, default):
        path = self.path(PAYLOAD + "/" + name)
        if path.is_file() and not path.is_symlink():
            if not self.testing and (path.stat().st_uid != 0 or path.stat().st_mode & 0o022):
                raise Failure("unsafe-payload-asset")
            if path.stat().st_size <= MAX_OUTPUT:
                return path.read_text(encoding="utf-8")
        return default

    def configure(self):
        uid, gid = self.user(create=True)
        self.private_dir(self.home + "/.config", uid, gid)
        if self.is_uml_runtime():
            run_user_parent = self.path("/run/user")
            if not run_user_parent.exists():
                run_user_parent.mkdir(parents=True, exist_ok=True, mode=0o755)
                if not self.testing:
                    os.chmod(run_user_parent, 0o755)
            self.private_dir("/run/user/%d" % uid, uid, gid)
            self.private_dir("/run/user/%d/orchestella" % uid, uid, gid)
        if self.profile == "desktop-labwc":
            self._ensure_gpu_token_ownership(uid, gid)
            self.retire_desktop_system_units()
            self.config(self.home + "/.config/labwc/rc.xml", self.payload_text("desktop-labwc-rc.xml", DEFAULT_LABWC_RC_XML))
            self.config(self.home + "/.config/labwc/menu.xml", self.payload_text("desktop-labwc-menu.xml", DEFAULT_LABWC_MENU_XML))
            self.config(self.home + "/.config/foot/foot.ini", "[main]\nfont=monospace:size=12\n")
            self.config(self.home + "/.config/waybar/config", '{"layer":"top","modules-left":["wlr/taskbar"],"modules-right":["clock"],"clock":{"format":"{:%H:%M}"}}\n')
            self.config(self.home + "/.config/orchestella/wayvnc.conf", "enable_auth=false\n")
            # DW-04: the fixed 9104 endpoint for audio-relay is session configuration
            # of the installed pulseaudio package; user edits of default.pa survive.
            self.config(self.home + "/.config/pulse/default.pa", self.payload_text("desktop-pulse-default.pa", PULSE_DEFAULT_PA))
            self.config(self.home + "/.config/pulse/client.conf", "autospawn = no\n")
            graphics = self.probe_desktop_graphics()
            self.user_unit(UNITS[self.profile][0], self.desktop_compositor_unit_body(graphics))
            self.user_unit(UNITS[self.profile][1], self.user_service_body("/usr/bin/python3 -B /usr/local/lib/orchestella/feature-session.py wayvnc", dependency="Requires=orchestella-desktop-compositor.service\nAfter=orchestella-desktop-compositor.service\nBindsTo=orchestella-desktop-compositor.service\n"))
            self.user_unit(DESKTOP_AUDIO_USER_UNIT, self.desktop_audio_unit_body())
            # The relays are root supervisors (root-only token/device FDs plus
            # privilege drop) and stay persistent system units. wayvnc-name
            # dependencies cannot cross the manager boundary, so readiness is
            # sequenced by start (wait_socket) and Restart=always retries until the
            # relay's backend returns; the STATUS gate still probes both managers.
            self.unit(UNITS[self.profile][2], self.service_body("/usr/bin/python3 -B /usr/local/lib/orchestella/display-relay.py --user " + self.username + " --transport " + self.display_transport(), user=False, restart=True))
            # G-05: audio data plane. Same root supervisor + privilege drop as the display
            # relay; the worker exits with "unavailable" until the guest PulseAudio endpoint
            # (127.0.0.1:9104) exists, and systemd restarts it. Not a readiness gate.
            audio_exec = "/usr/bin/python3 -B /usr/local/lib/orchestella/audio-relay.py --user " + self.username
            if self.audio_transport() == "uml-loopback":
                audio_exec += " --transport uml-loopback"
            self.unit(UNITS[self.profile][3], self.service_body(audio_exec, user=False, dependency="StartLimitIntervalSec=0\n", restart=True))
            self.enable_linger()
            self.user_reload()
        elif self.profile == "podman":
            self.configure_subids()
        elif self.profile == "code-server":
            self.config(self.home + "/.config/code-server/config.yaml", "bind-addr: 127.0.0.1:8080\nauth: password\npassword: " + os.urandom(32).hex() + "\ncert: false\n")
            self.credentials()
            pin = self.code_pin()
            cookie_path = self.directory / "code-server-cookie.json"
            cookie = read_json(cookie_path)
            if cookie is None:
                cookie = {"suffix": os.urandom(16).hex()}
                atomic_json(cookie_path, cookie)
            if not re.fullmatch("[0-9a-f]{32}", cookie.get("suffix", "")):
                raise Failure("invalid-cookie-suffix")
            if self.managed_editor():
                self.editor_data()
            command = self.editor_command(pin, cookie["suffix"], self.managed_editor())
            self.unit(UNITS[self.profile][0], self.service_body(command))
        self.run(["systemctl", "daemon-reload"], reason="unit-reload-failed")

    def configure_subids(self):
        starts = []
        missing = []
        for name in ("subuid", "subgid"):
            path = self.path("/etc/" + name)
            entries = path.read_text().splitlines() if path.exists() else []
            ranges = []
            own = []
            for line in entries:
                parts = line.split(":")
                if len(parts) != 3 or not parts[1].isdigit() or not parts[2].isdigit():
                    raise Failure("invalid-subid-ranges")
                start, count = int(parts[1]), int(parts[2])
                if start < 1 or count < 1 or start + count > 4294967295:
                    raise Failure("invalid-subid-ranges")
                ranges.append((start, start + count, parts[0]))
                if parts[0] == self.username:
                    own.append((start, count))
            for index, first in enumerate(ranges):
                for second in ranges[index + 1:]:
                    if max(first[0], second[0]) < min(first[1], second[1]):
                        raise Failure("overlapping-subid-ranges")
            if own and not any(count >= 65536 for _, count in own):
                raise Failure("subid-range-too-small")
            if not own:
                candidate = 100000
                while any(max(candidate, start) < min(candidate + 65536, end) for start, end, _ in ranges):
                    candidate += 65536
                starts.append(candidate)
                missing.append(name)
        for name, start in zip(missing, starts):
            self.run(["usermod", "--add-" + ("subuids" if name == "subuid" else "subgids"), "%d-%d" % (start, start + 65535), self.username], reason="subid-config-failed")
        if not self.testing:
            for helper in ("newuidmap", "newgidmap"):
                file = Path("/usr/bin", helper)
                if not file.is_file() or file.stat().st_uid != 0 or not file.stat().st_mode & stat.S_ISUID:
                    raise Failure("uidmap-helper-unavailable")

    def managed_editor(self):
        return (self.profile == "code-server" and self.is_uml_runtime() and
                self.distro() == {"distro": "debian", "distro_version": "13", "architecture": "arm64"})

    def editor_command(self, pin, suffix, managed):
        command = ("/opt/orchestella/code-server/%s/bin/code-server --config %s/.config/code-server/config.yaml "
                   "--cookie-suffix %s --disable-telemetry --disable-update-check" %
                   (pin["version"], self.home, suffix))
        if managed:
            command += " --ignore-last-opened --user-data-dir " + self.home + "/.orchestella-code-server"
        return command

    def editor_data(self):
        # The service creates its own private data as the ordinary account.
        uid, _ = self.user()
        home = self.path(self.home)
        data = home / ".orchestella-code-server"
        for path, owner in ((home.parent, 0), (home, uid), (data, uid)):
            try:
                info = path.lstat()
            except FileNotFoundError:
                if path == data:
                    return
                raise
            if not stat.S_ISDIR(info.st_mode) or not self.testing and (
                    info.st_uid != owner or info.st_mode & (0o077 if path == data else 0o022)):
                raise Failure("unsafe-directory")
        try:
            info = (data / "coder.json").lstat()
        except FileNotFoundError:
            return
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or
                not self.testing and (info.st_uid != uid or info.st_mode & 0o022)):
            raise Failure("unsafe-directory")

    def editor_unit(self):
        # Never silently replace a locally modified service or a foreign unit.
        path = self.path("/etc/systemd/system/" + UNITS["code-server"][0])
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > 8192 or
                not self.testing and (info.st_uid != 0 or info.st_mode & 0o022)):
            raise Failure("unit-collision")
        suffix = read_json(self.directory / "code-server-cookie.json", {}).get("suffix")
        if not isinstance(suffix, str) or not re.fullmatch("[0-9a-f]{32}", suffix):
            raise Failure("invalid-cookie-suffix")
        prefix = "# Orchestella owned unit schema=%s\n" % self.inputs()["units_version"]
        pin = self.code_pin()
        current = path.read_bytes()
        command = self.editor_command(pin, suffix, True)
        expected = (prefix + self.service_body(command)).encode()
        if current != expected and current != (prefix + self.service_body(self.editor_command(pin, suffix, False))).encode():
            raise Failure("unit-collision")
        return path, current, expected, command

    def verify_editor_unit(self):
        self.editor_data()
        _, current, expected, command = self.editor_unit()
        if current != expected:
            raise Failure("editor-upgrade-required")
        _, output = self.run(["systemctl", "show", "--property=ExecStart,NeedDaemonReload",
                              UNITS["code-server"][0]], timeout=15, merge_stderr=False)
        if ("NeedDaemonReload=no" not in output.splitlines() or output.count("argv[]=") != 1 or
                "argv[]=" + command + " ;" not in output):
            raise Failure("unit-reload-failed")

    def upgrade_editor(self):
        pin = self.code_pin()
        installed = self.path("/opt/orchestella/code-server/" + pin["version"])
        if (self.state().get("input_sha256") != pin["sha256"] or
                read_json(installed / ".orchestella-input.json", {}).get("sha256") != pin["sha256"] or
                not (installed / "bin/code-server").is_file()):
            raise Failure("installed-input-mismatch")
        self.credentials()
        self.editor_data()
        path, old, expected, _ = self.editor_unit()
        if old == expected:
            return False
        backup = self.directory / "code-server-before-workspace.service"
        if backup.is_symlink() or backup.exists() and backup.read_bytes() != old:
            raise Failure("unit-collision")
        if not backup.exists():
            atomic_bytes(backup, old)
        if backup.read_bytes() != old or path.read_bytes() != old:
            raise Failure("unit-collision")
        self.check_cancel()
        try:
            atomic_bytes(path, expected, 0o644)
            self.run(["systemctl", "daemon-reload"], reason="unit-reload-failed")
            self.verify_editor_unit()
        except (Failure, OSError):
            if not path.is_symlink() and path.read_bytes() == expected:
                atomic_bytes(path, old, 0o644)
                self.run(["systemctl", "daemon-reload"], reason="unit-reload-failed", cancellable=False)
            raise
        return True

    def code_pin(self):
        pin = self.inputs().get("code_server")
        if not isinstance(pin, dict) or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", str(pin.get("version", ""))):
            raise Failure("missing-input-pin")
        expected = "https://github.com/coder/code-server/releases/download/v{version}/code-server-{version}-linux-arm64.tar.gz".format(**pin)
        if pin.get("architecture") != "arm64" or pin.get("url") != expected or not re.fullmatch("[0-9a-f]{64}", str(pin.get("sha256", ""))) or not isinstance(pin.get("size"), int) or not 1 <= pin["size"] <= 512 << 20:
            raise Failure("invalid-input-pin")
        return pin

    def credentials(self, *, with_digest=False):
        path = self.path(self.home + "/.config/code-server/config.yaml")
        if not path.is_file() or path.is_symlink() or path.stat().st_size > 4096:
            raise Failure("unsafe-code-server-config")
        if not self.testing and (path.stat().st_uid != self.user()[0] or stat.S_IMODE(path.stat().st_mode) != 0o600):
            raise Failure("unsafe-code-server-config")
        config = path.read_bytes()
        values = {}
        try:
            lines = config.decode("utf-8").splitlines()
        except UnicodeDecodeError:
            raise Failure("unsafe-code-server-config") from None
        for line in lines:
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            if ":" not in line:
                raise Failure("unsafe-code-server-config")
            key, value = line.split(":", 1)
            if key in values:
                raise Failure("unsafe-code-server-config")
            values[key] = value.strip().strip('\"\'')
        if values.get("bind-addr") != "127.0.0.1:8080" or values.get("auth") != "password" or values.get("cert") != "false" or not re.fullmatch("[0-9a-f]{64}", values.get("password", "")):
            raise Failure("unsafe-code-server-config")
        password = values["password"]
        if len(set(password)) < 8 or any(password == password[:period] * (64 // period) for period in (1, 2, 4, 8, 16, 32)):
            raise Failure("weak-service-credential")
        if with_digest:
            import hashlib
            return password, hashlib.sha256(config).hexdigest()
        return password

    def verified_archive(self, pin, filename, redirect_hosts, deadline_seconds=600):
        import hashlib
        cache = self.private_dir("/var/cache/orchestella/features")
        archive = cache / filename
        if archive.is_symlink():
            raise Failure("unsafe-input-cache")
        if archive.exists():
            digest = hashlib.sha256()
            with archive.open("rb") as source:
                while chunk := source.read(1 << 20):
                    self.check_cancel()
                    digest.update(chunk)
            if archive.stat().st_size != pin["size"] or digest.hexdigest() != pin["sha256"]:
                raise Failure("cached-input-mismatch")
        else:
            import urllib.error
            import urllib.parse
            import urllib.request

            part = cache / ("." + self.profile + "-" + self.job + ".part")
            try:
                if self.testing:
                    source_path = self.root / self.fixture.get("archive", "missing-archive")
                    if not source_path.resolve().is_relative_to(self.root):
                        raise Failure("path-escape")
                    source = source_path.open("rb")
                else:
                    class FixedRedirect(urllib.request.HTTPRedirectHandler):
                        def redirect_request(self, request, fp, code, message, headers, newurl):
                            endpoint = urllib.parse.urlsplit(newurl)
                            if endpoint.scheme != "https" or endpoint.hostname not in redirect_hosts or endpoint.username or endpoint.password or endpoint.fragment or endpoint.port not in (None, 443):
                                raise Failure("download-endpoint-refused")
                            return super().redirect_request(request, fp, code, message, headers, newurl)
                    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), FixedRedirect())
                    source = opener.open(urllib.request.Request(pin["url"], headers={"User-Agent": "Orchestella-profilectl/1"}), timeout=15)
                digest = hashlib.sha256()
                size = 0
                deadline = time.monotonic() + deadline_seconds
                with source, part.open("xb") as output:
                    os.chmod(part, 0o600)
                    while chunk := source.read(1 << 20):
                        self.check_cancel()
                        if time.monotonic() >= deadline:
                            raise Failure("download-timeout")
                        size += len(chunk)
                        if size > pin["size"]:
                            raise Failure("input-size-mismatch")
                        output.write(chunk)
                        digest.update(chunk)
                    output.flush()
                    os.fsync(output.fileno())
                if size != pin["size"]:
                    raise Failure("input-size-mismatch")
                if digest.hexdigest() != pin["sha256"]:
                    raise Failure("input-hash-mismatch")
                os.replace(part, archive)
            except (urllib.error.URLError, TimeoutError):
                raise Failure("input-download-failed") from None
            finally:
                part.unlink(missing_ok=True)
        return archive

    def install_code(self):
        import hashlib
        import shutil
        pin = self.code_pin()
        self.save(phase="verified-download")
        archive = self.verified_archive(pin, "code-server-" + pin["version"] + ".tar.gz",
                                        ("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"))
        self.save(phase="verified-extract")
        base = self.path("/opt/orchestella/code-server")
        for parent in (self.path("/opt/orchestella"), base):
            if not parent.exists():
                parent.mkdir(parents=True, mode=0o755)
                os.chmod(parent, 0o755)
            if parent.is_symlink() or not self.testing and (parent.stat().st_uid != 0 or parent.stat().st_mode & 0o022):
                raise Failure("unsafe-install-directory")
        destination = base / pin["version"]
        if destination.exists():
            marker = read_json(destination / ".orchestella-input.json", {})
            if marker.get("sha256") != pin["sha256"] or not (destination / "bin/code-server").is_file():
                raise Failure("installed-input-collision")
            return
        if not re.fullmatch("[0-9a-f]{32}", self.job or ""):
            raise Failure("invalid-job")
        staging = base / (".staging-" + self.job)
        base_descriptor = None
        created = None
        if os.name == "posix":
            if not shutil.rmtree.avoids_symlink_attacks:
                raise Failure("secure-staging-cleanup-unavailable")
            base_descriptor = os.open(base, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            if base_descriptor is not None:
                os.mkdir(staging.name, 0o700, dir_fd=base_descriptor)
                created = os.stat(staging.name, dir_fd=base_descriptor, follow_symlinks=False)
            else:
                # Windows is supported only for the sentinel-gated synthetic runner.
                staging.mkdir(mode=0o700)
                created = staging.lstat()
            top = "code-server-" + pin["version"] + "-linux-arm64"
            total = 0
            members = []
            try:
                import tarfile

                with tarfile.open(archive, "r:gz") as tar:
                    for entry in tar:
                        self.check_cancel()
                        name = PurePosixPath(entry.name)
                        if name.is_absolute() or ".." in name.parts or not name.parts or name.parts[0] != top or entry.isdev() or entry.isfifo():
                            raise Failure("unsafe-input-archive")
                        total += entry.size
                        if total > 2147483648 or len(members) >= 100000:
                            raise Failure("input-extraction-limit")
                        members.append(entry)
                    def checked_data_filter(member, path):
                        # Also runs during extraction, before each file/link, not just inventory.
                        self.check_cancel()
                        return tarfile.data_filter(member, path)
                    tar.extractall(staging, members=members, filter=checked_data_filter)
            except (tarfile.TarError, ValueError):
                raise Failure("unsafe-input-archive") from None
            self.check_cancel()
            # The parent service owner never inherits tar-supplied writable or special modes.
            for directory, directories, files in os.walk(staging / top):
                self.check_cancel()
                os.chmod(directory, 0o755)
                for name in files:
                    self.check_cancel()
                    file = Path(directory, name)
                    if not file.is_symlink():
                        os.chmod(file, 0o755 if file.stat().st_mode & 0o111 else 0o644)
            executable = staging / top / "bin/code-server"
            if not executable.is_file() or not executable.resolve().is_relative_to(staging / top):
                raise Failure("input-executable-missing")
            self.check_cancel()
            os.chmod(staging / top, 0o755)
            atomic_json(staging / top / ".orchestella-input.json", {"version": pin["version"], "size": pin["size"], "sha256": pin["sha256"], "url": pin["url"]})
            self.check_cancel()
            if base_descriptor is not None:
                os.rename(staging.name + "/" + top, pin["version"], src_dir_fd=base_descriptor, dst_dir_fd=base_descriptor)
            else:
                os.rename(staging / top, destination)
        finally:
            try:
                if created is not None:
                    try:
                        current = (os.stat(staging.name, dir_fd=base_descriptor, follow_symlinks=False)
                                   if base_descriptor is not None else staging.lstat())
                    except FileNotFoundError:
                        current = None
                    if current is not None:
                        if not stat.S_ISDIR(current.st_mode) or (current.st_dev, current.st_ino) != (created.st_dev, created.st_ino):
                            raise Failure("unsafe-staging-cleanup")
                        # Only our exact created directory, anchored to the fixed parent FD.
                        # A published target was moved outside it and is never a cleanup target.
                        if base_descriptor is not None:
                            shutil.rmtree(staging.name, dir_fd=base_descriptor)
                        else:
                            shutil.rmtree(staging)
            finally:
                if base_descriptor is not None:
                    os.close(base_descriptor)

    def code_port(self):
        port = self.fixture.get("http_port", 8080) if self.testing else 8080
        if not isinstance(port, int) or not 1024 <= port <= 65535:
            raise Failure("invalid-test-port")
        return port

    @staticmethod
    def port_open(port, address="127.0.0.1"):
        import socket
        try:
            with socket.create_connection((address, port), timeout=0.3):
                return True
        except OSError:
            return False

    def listener_present(self, address, port):
        import socket
        # Passive observation: no connection, accept, or listener consumption.
        endpoint = socket.inet_aton(address)[::-1].hex().upper() + ":%04X" % port
        file = self.path("/proc/net/tcp")
        if not file.is_file() or file.stat().st_size > (1 << 20):
            return False
        uid, _ = self.user()
        for line in file.read_text().splitlines()[1:]:
            fields = line.split()
            if len(fields) >= 8 and fields[1].upper() == endpoint and fields[3] == "0A" and fields[7] == str(uid):
                return True
        return False

    @contextmanager
    def _code_http_window(self, deadline):
        # Only the dedicated UML START worker uses this timer. Socket timeouts alone
        # restart on each read and cannot bound a response arriving in small pieces.
        if deadline is None:
            yield
            return
        if signal.getitimer(signal.ITIMER_REAL) != (0, 0):
            raise Failure("command-failed")

        def tick(*_):
            self.check_cancel()
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise Failure("command-timeout")
            signal.setitimer(signal.ITIMER_REAL, min(0.25, remaining))

        previous = signal.signal(signal.SIGALRM, tick)
        try:
            tick()
            yield
            self.check_cancel()
            if time.monotonic() >= deadline:
                raise Failure("command-timeout")
        finally:
            signal.setitimer(signal.ITIMER_REAL, 0)
            signal.signal(signal.SIGALRM, previous)

    def http(self, method, path, port, headers=None, body=None, address="127.0.0.1", deadline=None):
        import http.client

        empty_window = (path == "/?ew=true" and method == "GET" and deadline is not None
                        and self.profile == "code-server" and "Cookie" in (headers or {}))
        if not path.startswith("/") or ("?" in path and not empty_window) or "#" in path:
            raise Failure("unsafe-health-endpoint")
        timeout = 1
        # Only _verify_uml_code_start supplies a deadline. Cold workbench loading,
        # login and the authenticated response have different costs on ARM64.
        if deadline is not None:
            self.check_cancel()
            if path == "/healthz":
                budget = 5
            elif method == "POST":
                budget = 15
            else:
                budget = 30 if "Cookie" in (headers or {}) else 12
            now = time.monotonic()
            deadline = min(deadline, now + budget)
            # Subtracting now from the rounded stage deadline can exceed the budget by one ULP.
            timeout = min(budget, deadline - now)
            if timeout <= 0:
                raise Failure("command-timeout")
        connection = http.client.HTTPConnection(address, port, timeout=timeout)
        try:
            with self._code_http_window(deadline):
                connection.request(method, path, body=body, headers=headers or {})
                response = connection.getresponse()
                length = response.length
                data = response.read(MAX_OUTPUT + 1)
                if len(data) > MAX_OUTPUT:
                    raise Failure("health-response-too-large")
                if self.profile == "code-server" and length is not None and len(data) != length:
                    raise Failure("code-server-unhealthy")
                return response.status, dict(response.getheaders()), data
        except http.client.HTTPException:
            if self.profile != "code-server":
                raise
            raise Failure("code-server-unhealthy") from None
        finally:
            connection.close()

    def code_health(self, deadline=None, expected_config=None):
        from http.cookies import CookieError, SimpleCookie
        import urllib.parse

        if expected_config is None:
            password = self.credentials()
        else:
            password, digest = self.credentials(with_digest=True)
            if digest != expected_config:
                raise Failure("auth-unverified")
        port = self.code_port()
        status, _, _ = self.http("GET", "/", port, {"Accept": "text/html"}, deadline=deadline)
        if status not in (302, 303, 401, 403):
            raise Failure("code-server-auth-failed")
        status, _, data = self.http("GET", "/healthz", port, {"Accept": "application/json"}, deadline=deadline)
        health = json.loads(data) if status == 200 else None
        if not isinstance(health, dict) or health.get("status") != "alive":
            raise Failure("code-server-unhealthy")
        status, headers, _ = self.http("POST", "/login", port, {"Content-Type": "application/x-www-form-urlencoded"},
                                       urllib.parse.urlencode({"password": password}).encode(), deadline=deadline)
        cookie = SimpleCookie()
        try:
            cookie.load(headers.get("Set-Cookie", headers.get("set-cookie", "")))
        except CookieError:
            raise Failure("code-server-auth-failed") from None
        suffix = read_json(self.directory / "code-server-cookie.json", {}).get("suffix", "")
        if not re.fullmatch("[0-9a-f]{32}", suffix):
            raise Failure("auth-unverified")
        cookie_name = "code-server-session-" + suffix
        session = cookie.get(cookie_name)
        if status not in (302, 303) or session is None or not session.value or len(session.value) > 4096:
            raise Failure("code-server-auth-failed")
        # The authenticated root redirects to the previous project on older units.
        # Request an empty workbench for this probe only. No redirect or login replay.
        target = "/?ew=true" if deadline is not None else "/"
        status, _, data = self.http("GET", target, port, {"Cookie": cookie_name + "=" + session.value, "Accept": "text/html"},
                                    deadline=deadline)
        if status != 200 or not any(marker in data.lower() for marker in (b"vscode", b"workbench")):
            raise Failure("code-server-auth-failed")

    def _uml_code_bus(self):
        return (not self.testing and self.is_uml_runtime() and
                self.distro() == {"distro": "debian", "distro_version": "13", "architecture": "arm64"})

    def code_invocation(self, deadline=None):
        # A unit can restart within the same boot and reuse the same loopback port.
        self.check_cancel()
        timeout = 0.7
        if self._uml_code_bus():
            # Keep the whole lookup (including library discovery) within one helper budget.
            timeout = 1
            end = time.monotonic() + timeout
            deadline = end if deadline is None else min(end, deadline)
            if deadline <= time.monotonic():
                raise Failure("command-timeout")
            value = _code_bus_invocation(deadline, self.check_cancel)
            self.check_cancel()
            if deadline <= time.monotonic():
                raise Failure("command-timeout")
            if value is not NotImplemented:
                return value
        if deadline is not None:
            timeout = min(timeout, deadline - time.monotonic())
            if timeout <= 0:
                raise Failure("command-timeout")
        _, output = self.run(["systemctl", "show", "--property=ActiveState,InvocationID", UNITS["code-server"][0]],
                             timeout=timeout, merge_stderr=False)
        if deadline is not None and time.monotonic() >= deadline:
            raise Failure("command-timeout")
        fields = dict(line.split("=", 1) for line in output.splitlines() if "=" in line)
        if fields.get("ActiveState") != "active":
            return None
        invocation = fields.get("InvocationID", "")
        if not re.fullmatch("[0-9a-f]{32}", invocation) or invocation == "0" * 32:
            raise Failure("service-not-active")
        return invocation

    def code_current(self, state):
        return (state.get("verified_boot") == self.boot_id()
                and bool(state.get("code_invocation"))
                and self.code_invocation() == state["code_invocation"]
                and self.port_open(self.code_port()))

    def start_code(self):
        if self.managed_editor():
            self.verify_editor_unit()
        _, config_digest = self.credentials(with_digest=True)
        pin = self.code_pin()
        installed = self.path("/opt/orchestella/code-server/" + pin["version"])
        if read_json(installed / ".orchestella-input.json", {}).get("sha256") != pin["sha256"]:
            raise Failure("installed-input-mismatch")
        rc, _ = self.run(["systemctl", "is-active", "--quiet", UNITS[self.profile][0]], required=False)
        if rc and self.port_open(self.code_port()):
            raise Failure("port-conflict")
        self.save(phase="code-server-service", health="unverified")
        self.run(["systemctl", "start", UNITS[self.profile][0]], timeout=20, reason="code-server-start-failed")
        deadline = time.monotonic() + (3 if self.testing else 120)
        invocation = self._verify_code_start(deadline, config_digest)
        if self.credentials(with_digest=True)[1] != config_digest:
            raise Failure("auth-unverified")
        self.check_cancel()
        if self._uml_code_bus() and time.monotonic() >= deadline:
            raise Failure("command-timeout")
        self.save(state="ready", phase="authenticated-http", reason="none", health="authenticated-http", code_server_version=pin["version"],
                  service_origin="http://127.0.0.1:8080", guest_relay=False, guest_relay_address="none", authenticationConfigured=True,
                  code_invocation=invocation, config_sha256=config_digest,
                  **({"editor_data_version": 1} if self.managed_editor() else {}))

    def _verify_code_start(self, deadline, config_digest=None):
        if self._uml_code_bus():
            return self._verify_uml_code_start(deadline, config_digest)
        # Preserve the existing authentication and retry policy for other runtimes.
        reason = "code-server-unhealthy"
        while time.monotonic() < deadline:
            self.check_cancel()
            invocation = self.code_invocation()
            if not invocation:
                raise Failure("service-not-active")
            try:
                self.code_health()
                if self.code_invocation() != invocation:
                    raise Failure("service-not-active")
                return invocation
            except (Failure, OSError, ValueError) as error:
                reason = error.reason if isinstance(error, Failure) else "code-server-unhealthy"
                time.sleep(0.1)
        raise Failure(reason)

    def _verify_uml_code_start(self, deadline, config_digest):
        reason = "code-server-unhealthy"
        invocation = None
        authenticated = False
        while time.monotonic() < deadline:
            self.check_cancel()
            try:
                current = self.code_invocation(deadline)
                if not current or (invocation and current != invocation):
                    raise Failure("service-not-active")
                invocation = current
                if not self.listener_present("127.0.0.1", self.code_port()):
                    raise Failure("service-not-active" if authenticated else "code-server-unhealthy")
                if authenticated:
                    if time.monotonic() >= deadline:
                        raise Failure("command-timeout")
                    return invocation
            except (Failure, OSError, ValueError) as error:
                reason = error.reason if isinstance(error, Failure) else "code-server-unhealthy"
                if reason not in ("command-timeout", "code-server-unhealthy"):
                    raise
                time.sleep(max(0, min(0.25, deadline - time.monotonic())))
                continue
            # Retry only passive checks. Never replay the password after an ambiguous response.
            self.check_cancel()
            try:
                self.code_health(deadline, config_digest)
            except (OSError, ValueError):
                raise Failure("code-server-unhealthy") from None
            authenticated = True
            reason = "command-timeout"
        raise Failure(reason)

    def _code_status(self, state, ready_probe):
        try:
            invocation = self.code_invocation()
        except Failure as error:
            if not self._uml_code_bus() or error.reason == "cancelled":
                raise
            if error.reason in ("command-timeout", "command-failed"):
                # A failed read must neither authorize OPEN nor erase a verified generation on disk.
                # Keep installed=true so the user can still request STOP through the ordinary UI.
                return dict(state, state="failed", phase="verification-pending", reason=error.reason,
                            generation="none", authenticationConfigured=False, health="unverified")
            if error.reason not in ("restart-required", "service-not-active"):
                raise
            return self._reconcile_if_unchanged(
                ready_probe, state="failed", phase="restart-required", reason=error.reason,
                generation="none", authenticationConfigured=False, health="unverified")
        if not invocation or invocation != state.get("code_invocation"):
            return self._reconcile_if_unchanged(
                ready_probe, state="installed" if invocation and not self._uml_code_bus() else "failed",
                phase="restart-required" if invocation else "stopped",
                reason="restart-required" if invocation else "service-not-active",
                generation="none", authenticationConfigured=False, health="unverified")
        if not self.port_open(self.code_port()):
            # The unit can remain active after its HTTP listener disappears.
            return self._reconcile_if_unchanged(
                ready_probe, state="failed", phase="restart-required",
                reason="code-server-unhealthy", generation="none",
                authenticationConfigured=False, health="unverified")
        return state

    def relay_profile(self, expose):
        if self.profile != "code-server":
            raise Failure("unsupported-action")
        address, port = "192.168.127.15", 18080
        if expose:
            if not self.code_current(self.state()):
                raise Failure("service-not-active")
            try:
                self.credentials()
                self.code_health()
            except (Failure, OSError, ValueError):
                raise Failure("auth-unverified") from None
            if not self.code_current(self.state()):
                raise Failure("service-not-active")
            _, available = self.run(["ip", "-4", "-o", "addr", "show", "scope", "global"], reason="guest-relay-address-unavailable")
            if address not in re.findall(r"inet ([0-9.]+)/", available):
                raise Failure("guest-relay-address-unavailable")
            self.unit(UNITS[self.profile][1], self.service_body("/usr/bin/python3 -B /usr/local/lib/orchestella/feature-session.py nic-relay 192.168.127.15 18080", "NoNewPrivileges=yes\n", dependency="Requires=orchestella-code-server.service\nAfter=orchestella-code-server.service\nBindsTo=orchestella-code-server.service\n"))
            self.run(["systemctl", "daemon-reload"])
            self.run(["systemctl", "start", UNITS[self.profile][1]], reason="guest-relay-start-failed")
            deadline = time.monotonic() + 10
            while not self.listener_present(address, port):
                self.check_cancel()
                self.run(["systemctl", "is-active", "--quiet", UNITS[self.profile][1]], reason="guest-relay-start-failed")
                if time.monotonic() >= deadline:
                    raise Failure("guest-relay-listener-missing")
                time.sleep(0.1)
            uid, _ = self.user()
            atomic_json(self.path("/run/user/%d/orchestella/code-server-relay.json" % uid), {"address": address, "port": port, "explicit": True})
            self.save(state="ready", phase="guest-relay", reason="none", guest_relay=True, guest_relay_address=address, guest_relay_port=port)
        else:
            self.run(["systemctl", "stop", UNITS[self.profile][1]], timeout=10, required=False, cancellable=False)
            rc, _ = self.run(["systemctl", "is-active", "--quiet", UNITS[self.profile][1]], required=False, cancellable=False)
            if not rc or self.listener_present(address, port):
                raise Failure("listener-still-present")
            uid, _ = self.user()
            self.path("/run/user/%d/orchestella/code-server-relay.json" % uid).unlink(missing_ok=True)
            current = self.state()
            verified = current["health"] == "authenticated-http" and self.code_current(current)
            reset = {} if verified else dict(health="unverified", authenticationConfigured=False, generation="none")
            self.save(state="ready" if verified else "installed", phase="loopback", reason="none",
                      guest_relay=False, guest_relay_address="none", guest_relay_port=0, **reset)

    def wait_socket(self, guest, unit):
        deadline = time.monotonic() + 30
        path = self.path(guest)
        while time.monotonic() < deadline:
            self.check_cancel()
            if path.exists() and not path.is_symlink():
                info = path.stat()
                if self.testing or stat.S_ISSOCK(info.st_mode) and info.st_uid == self.user()[0]:
                    return
            self.unit_ctl(["is-active", "--quiet", unit], timeout=2, reason="service-not-active")
            time.sleep(0.1)
        raise Failure("display-socket-timeout")

    def display_transport(self):
        if self.is_uml_runtime():
            return "uml-loopback"
        file = self.path("/proc/cmdline")
        words = file.read_text().split() if file.is_file() and file.stat().st_size < 4096 else []
        markers = [word for word in words if word.startswith("droidlayer.vsock_control_port=")]
        if not markers:
            return "virtio"
        if markers == ["droidlayer.vsock_control_port=9100"]:
            return "vsock"
        raise Failure("display-transport-unsupported")

    def audio_transport(self):
        return "uml-loopback" if self.is_uml_runtime() else "virtio"

    def prepare_display_transport(self):
        transport = self.display_transport()
        if transport == "virtio":
            self.prepare_display_device()
        elif transport == "uml-loopback":
            if self.testing:
                if self.fixture.get("uml_loopback_unsupported"):
                    raise Failure("display-transport-unsupported")
            else:
                if not Path(PAYLOAD + "/display-relay.py").is_file():
                    raise Failure("display-relay-unavailable")
                rc, _ = self.unit_ctl(["is-active", "--quiet", UNITS[self.profile][2]], required=False)
                if rc:
                    import socket
                    try:
                        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                            probe.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                            probe.bind(("127.0.0.1", UML_DISPLAY_RELAY_PORT))
                            probe.listen(1)
                    except OSError:
                        raise Failure("display-transport-unsupported") from None
        else:
            if self.testing:
                if not self.fixture.get("vsock_supported"):
                    raise Failure("display-transport-unsupported")
            else:
                rc, _ = self.unit_ctl(["is-active", "--quiet", UNITS[self.profile][2]], required=False)
                if rc:
                    import socket
                    try:
                        with socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM) as probe:
                            probe.bind((socket.VMADDR_CID_ANY, 9103))
                            probe.listen(1)
                    except (OSError, AttributeError):
                        raise Failure("display-transport-unsupported") from None
        self.save(display_transport=transport)

    def prepare_display_device(self):
        if self.testing:
            return
        link = Path("/dev/virtio-ports/orchestella.display")
        try:
            target = link.resolve(strict=True)
            if target.parent != Path("/dev") or not re.fullmatch(r"vport[0-9]+p[0-9]+", target.name):
                raise Failure("unsafe-display-device")
            info = target.stat()
            name = Path("/sys/class/virtio-ports", target.name, "name").read_text().strip()
            if not stat.S_ISCHR(info.st_mode) or info.st_uid != 0 or name != "orchestella.display":
                raise Failure("unsafe-display-device")
            os.chmod(target, 0o600)
            rule = Path("/etc/udev/rules.d/71-orchestella-display.rules")
            prefix = "# Orchestella owned display device rule\n"
            if rule.is_symlink() or rule.exists() and not rule.read_text().startswith(prefix):
                raise Failure("display-rule-collision")
            atomic_bytes(rule, (prefix + 'SUBSYSTEM=="virtio-ports", ATTR{name}=="orchestella.display", OWNER="root", GROUP="root", MODE="0600"\n').encode(), 0o644)
        except OSError:
            raise Failure("display-device-unavailable") from None

    def capture_desktop(self, extra_updates=None, save_intermediate=True, require_idle_job=False):
        import hashlib
        uid, _ = self.user()
        capture = self.path("/run/user/%d/orchestella/capture-%s.ppm" % (uid, self.job))
        if save_intermediate:
            self.save(phase="guest-capture", capture="unverified")
        try:
            self.as_user(["grim", "-t", "ppm", str(capture)], timeout=20, reason="capture-unverified")
            if capture.is_symlink():
                raise Failure("capture-unverified")
            descriptor = os.open(capture, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
            with os.fdopen(descriptor, "rb") as source:
                if os.fstat(source.fileno()).st_size > (16 << 20):
                    raise Failure("capture-too-large")
                data = source.read((16 << 20) + 1)
            match = re.match(rb"P6\s([0-9]+)\s([0-9]+)\s255\s", data)
            if not match:
                raise Failure("capture-unverified")
            width, height = int(match[1]), int(match[2])
            view = memoryview(data)[match.end():]
            if not 1 <= width <= 4096 or not 1 <= height <= 4096 or width * height > 4194304 or len(view) != width * height * 3:
                raise Failure("capture-unverified")
            first = bytes(view[:3])
            tile_block = first * 1024
            step = len(tile_block)
            solid = True
            for offset in range(0, len(view), step):
                chunk = view[offset:offset + step]
                expected = tile_block if len(chunk) == step else first * (len(chunk) // 3)
                if chunk != expected:
                    solid = False
                    break
            if solid:
                raise Failure("capture-no-client-content")
            self.check_cancel()
            updates = {
                "capture": "verified",
                "capture_generation": self.job,
                "capture_sha256": hashlib.sha256(data).hexdigest(),
                "width": width,
                "height": height,
                "capture_width": width,
                "capture_height": height,
            }
            if extra_updates:
                updates.update(extra_updates)
            self._save(updates, require_idle_job=require_idle_job)
        finally:
            capture.unlink(missing_ok=True)

    def desktop_clients(self):
        uid, _ = self.user()
        if self.testing:
            if self.fixture.get("no_clients"):
                raise Failure("desktop-client-unavailable")
            return
        path = Path("/run/user/%d/orchestella/desktop-clients.json" % uid)
        if path.is_symlink():
            raise Failure("desktop-client-unavailable")
        value = read_json(path, {})
        for name in ("foot", "waybar"):
            pid = value.get(name)
            if not isinstance(pid, int) or process_identity(pid) is None:
                raise Failure("desktop-client-unavailable")
            try:
                status = Path("/proc/%d/status" % pid).read_text()
                owner = re.search(r"^Uid:\s+(\d+)", status, re.MULTILINE)
                executable = Path("/proc/%d/exe" % pid).resolve()
                if not owner or int(owner[1]) != uid or executable != Path("/usr/bin/" + name).resolve():
                    raise Failure("desktop-client-unavailable")
            except OSError:
                raise Failure("desktop-client-unavailable") from None

    def _start_desktop_compositor(self, uid):
        self.unit_ctl(["start", UNITS[self.profile][0]], timeout=20, reason="compositor-start-failed")
        deadline = time.monotonic() + 30
        while True:
            try:
                display = self.display_name()
                break
            except Failure:
                self.check_cancel()
                self.unit_ctl(["is-active", "--quiet", UNITS[self.profile][0]], reason="service-not-active")
                if time.monotonic() >= deadline:
                    raise Failure("desktop-session-timeout") from None
                time.sleep(0.1)
        self.wait_socket("/run/user/%d/%s" % (uid, display), UNITS[self.profile][0])
        return display

    def prepare_uml_clipboard(self, uid, gid):
        # The root bridge writes here and the ordinary desktop user consumes it.
        fifo = self.path("/run/orchestella/clipboard-inbound.fifo")
        fifo.parent.mkdir(parents=True, exist_ok=True, mode=0o755)
        try:
            os.mkfifo(fifo, 0o600)
            if not self.testing:
                os.chown(fifo, uid, gid)
        except FileExistsError:
            pass
        info = fifo.lstat()
        if not stat.S_ISFIFO(info.st_mode) or stat.S_IMODE(info.st_mode) != 0o600 \
                or (not self.testing and (info.st_uid, info.st_gid) != (uid, gid)):
            raise Failure("unsafe-clipboard-fifo")

    def start_profile(self):
        if self.profile == "desktop-labwc":
            uid, gid = self.user()
            self._ensure_gpu_token_ownership(uid, gid)
            if self.is_uml_runtime() and hasattr(os, "mkfifo"):
                self.prepare_uml_clipboard(uid, gid)
            if not self.testing and not Path(PAYLOAD + "/display-relay.py").is_file():
                raise Failure("display-relay-unavailable")
            graphics = self.probe_desktop_graphics()
            # wlroots' own Vulkan and GLES2 renderers both need a DRM fd.
            # Keep the real renderer name: a live host must independently
            # acknowledge any offloaded blend, even after a successful start.
            if (graphics.get("vk_host") and self.desktop_blend_available()
                    and self._can_preserve_client_vulkan_remoting(uid, gid, graphics)):
                graphics.update(compositor_renderer="pixman", desktop_blend=True,
                                compositor_fallback_reason="headless-compositor-pixman")
            self.save(phase="compositor", capture="unverified", protocols="unverified",
                      **self._desktop_graphics_state_fields(graphics))
            # Linger keeps the user manager boot-persistent; starting it explicitly
            # only closes the enable-linger race right after install or first boot.
            self.run(["systemctl", "start", "user@%d.service" % uid], reason="user-service-unavailable")
            self.ensure_desktop_compositor_unit(graphics, reload_if_changed=True)
            self._sync_user_gpu_environment(graphics)
            try:
                self._start_desktop_compositor(uid)
            except Cancelled:
                raise
            except Failure:
                if not graphics.get("hardware_accelerated"):
                    raise
                # Single-shot automatic fallback to pixman so desktop never black-screens.
                self.unit_ctl(["stop", UNITS[self.profile][0]], timeout=10, required=False, cancellable=False)
                self.path("/run/user/%d/orchestella/desktop-clients.json" % uid).unlink(missing_ok=True)
                if self._can_preserve_client_vulkan_remoting(uid, gid, graphics):
                    graphics = {
                        **graphics,
                        "desktop_blend": False,
                        "compositor_renderer": "pixman",
                        "fallback_reason": "",
                        "compositor_fallback_reason": "headless-compositor-pixman",
                    }
                else:
                    graphics = self._software_desktop_graphics(
                        "compositor-init-failed",
                        gl_version=graphics.get("gl_version", ""),
                        vk_api_version=graphics.get("vk_api_version", ""),
                    )
                self.ensure_desktop_compositor_unit(graphics, reload_if_changed=True)
                self._sync_user_gpu_environment(graphics)
                self.save(**self._desktop_graphics_state_fields(graphics))
                self._start_desktop_compositor(uid)
            self.save(phase="wayland-protocols")
            _, protocols = self.as_user(["wayland-info"], timeout=15, reason="wayland-probe-failed")
            if any(name not in protocols for name in ("zwlr_virtual_pointer_manager_v1", "zwp_virtual_keyboard_manager_v1", "zwlr_screencopy_manager_v1")):
                raise Failure("wayland-protocol-unavailable")
            self.save(protocols="verified", phase="desktop-clients")
            deadline = time.monotonic() + 10
            while True:
                try:
                    self.desktop_clients()
                    break
                except Failure:
                    if time.monotonic() >= deadline:
                        raise
                    self.check_cancel()
                    time.sleep(0.1)
            self.capture_desktop()
            self.save(phase="wayvnc")
            self.unit_ctl(["start", UNITS[self.profile][1]], timeout=20, reason="wayvnc-start-failed")
            self.wait_socket("/run/user/%d/orchestella/wayvnc.sock" % uid, UNITS[self.profile][1])
            self.prepare_display_transport()
            self.unit_ctl(["start", UNITS[self.profile][2]], timeout=20, reason="display-relay-start-failed")
            for unit in UNITS[self.profile][:3]:
                self.unit_ctl(["is-active", "--quiet", unit], reason="service-not-active")
            self.check_cancel()
            self.save(state="awaiting-frame", phase="host-frame-confirmation", reason="awaiting-host-frame",
                      audio_relay="unverified", audio_relay_reason="none",
                      **self._desktop_graphics_state_fields(graphics))
            self.queue_audio_relay()
        elif self.profile == "code-server":
            self.start_code()
        elif self.profile == "podman":
            self.start_podman()
        elif self.profile == "docker-cli":
            self.as_user(["docker", "--version"], reason="docker-cli-unavailable")
            # Do not start a root daemon; the distribution's CLI package may also contain one.
            self.save(state="installed", phase="cli-verified", reason="daemon-unverified", docker_cli="verified", docker_daemon="unverified")
        elif self.profile == "docker-engine":
            self.start_docker_engine()

    def prepare_audio_device(self):
        if self.audio_transport() == "uml-loopback":
            if not self.testing and not Path(PAYLOAD + "/audio-relay.py").is_file():
                raise Failure("audio-relay-unavailable")
            return
        if self.testing:
            return
        link = Path("/dev/virtio-ports/orchestella.audio")
        try:
            target = link.resolve(strict=True)
            if target.parent != Path("/dev") or not re.fullmatch(r"vport[0-9]+p[0-9]+", target.name):
                raise Failure("unsafe-audio-device")
            info = target.stat()
            name = Path("/sys/class/virtio-ports", target.name, "name").read_text().strip()
            if not stat.S_ISCHR(info.st_mode) or info.st_uid != 0 or name != "orchestella.audio":
                raise Failure("unsafe-audio-device")
            os.chmod(target, 0o600)
            rule = Path("/etc/udev/rules.d/71-orchestella-audio.rules")
            prefix = "# Orchestella owned audio device rule\n"
            if rule.is_symlink() or rule.exists() and not rule.read_text().startswith(prefix):
                raise Failure("audio-rule-collision")
            atomic_bytes(rule, (prefix + 'SUBSYSTEM=="virtio-ports", ATTR{name}=="orchestella.audio", OWNER="root", GROUP="root", MODE="0600"\n').encode(), 0o644)
        except OSError:
            raise Failure("audio-device-unavailable") from None

    def ensure_desktop_audio_unit(self):
        uid, gid = self.user()
        self.private_dir(self.home + "/.config", uid, gid)
        self.config(self.home + "/.config/pulse/default.pa", self.payload_text("desktop-pulse-default.pa", PULSE_DEFAULT_PA))
        self.config(self.home + "/.config/pulse/client.conf", "autospawn = no\n")
        unit_path = self.path(self.home + "/.config/systemd/user/" + DESKTOP_AUDIO_USER_UNIT)
        if not unit_path.exists():
            self.user_unit(DESKTOP_AUDIO_USER_UNIT, self.desktop_audio_unit_body())
            self.user_reload()

    def _start_optional_audio_unit(self, unit, timeout, default_reason):
        try:
            self.unit_ctl(["start", "--no-block", unit], timeout=timeout, reason=default_reason)
            return "none"
        except Cancelled:
            raise
        except (Failure, OSError) as error:
            return error.reason if isinstance(error, Failure) else default_reason

    def queue_audio_relay(self):
        # Publish video readiness before submitting the optional audio jobs. The
        # start generation remains the owner while queueing so STOP can cancel it.
        timeout = self.fixture.get("audio_start_seconds", 2) if self.testing else 2
        device_reason = "none"
        pulse_reason = "none"
        if self.profile == "desktop-labwc":
            try:
                self.prepare_audio_device()
            except (Failure, OSError) as error:
                device_reason = error.reason if isinstance(error, Failure) else "audio-device-unavailable"
            try:
                self.ensure_desktop_audio_unit()
            except Cancelled:
                raise
            except (Failure, OSError) as error:
                pulse_reason = error.reason if isinstance(error, Failure) else "pulseaudio-start-failed"
            else:
                pulse_reason = self._start_optional_audio_unit(
                    DESKTOP_AUDIO_USER_UNIT, timeout, "pulseaudio-start-failed")
        relay_reason = self._start_optional_audio_unit(
            UNITS[self.profile][3], timeout, "audio-relay-start-failed")
        reason = relay_reason if relay_reason != "none" else (
            pulse_reason if pulse_reason != "none" else device_reason)
        with self.mutex():
            self.check_cancel()
            state = self.state()
            if reason != "none" and state["generation"] == self.job and state["state"] in ("awaiting-frame", "ready"):
                state.update(audio_relay_reason=reason, updated_at=int(time.time()))
                atomic_json(self.directory / (self.profile + ".json"), state)

    def start_podman(self):
        uid, gid = self.user()
        self.configure_subids()
        self.save(phase="rootless-kernel", container_info="unverified", container_run="unverified")
        self.run(["systemctl", "start", "user@%d.service" % uid], reason="user-service-unavailable")
        self.as_user(["unshare", "--user", "--map-root-user", "true"], reason="userns-unavailable")
        _, mapping = self.as_user(["podman", "unshare", "cat", "/proc/self/uid_map"], reason="uidmap-unavailable")
        ranges = [line.split() for line in mapping.splitlines()]
        if not any(len(row) == 3 and row[2].isdigit() and int(row[2]) >= 65536 for row in ranges):
            raise Failure("uidmap-unavailable")
        for probe in ("seccomp", "cgroup"):
            _, output = self.as_user(["python3", "-B", PAYLOAD + "/rootless-probe.py", probe, str(self.user()[0])], reason=probe + "-unavailable")
            value = json.loads(output)
            if not value.get("seccomp" if probe == "seccomp" else "cgroup2"):
                raise Failure(probe + "-unavailable")
        _, output = self.as_user(["podman", "unshare", "python3", "-B", PAYLOAD + "/rootless-probe.py", "overlay", str(self.user()[0])], reason="overlay-unavailable")
        overlay = json.loads(output).get("overlay")
        if overlay not in ("native", "fuse"):
            raise Failure("overlay-unavailable")
        self.save(phase="podman-info", userns="verified", cgroup2="verified", seccomp="verified", overlay=overlay)
        _, output = self.as_user(["podman", "info", "--format", "json"], timeout=60, reason="podman-info-failed")
        info = json.loads(output)
        if not info.get("host", {}).get("security", {}).get("rootless"):
            raise Failure("podman-not-rootless")
        if not info["host"]["security"].get("seccompEnabled") or info["host"].get("cgroupVersion") != "v2" or info.get("store", {}).get("graphDriverName") != "overlay":
            raise Failure("podman-capability-unavailable")
        self.save(container_info="verified", phase="container-run")
        pin = self.inputs().get("podman_acceptance", {})
        if not re.fullmatch(r"quay.io/podman/hello@sha256:[0-9a-f]{64}", pin.get("hello", "")) or not re.fullmatch(r"docker.io/library/alpine@sha256:[0-9a-f]{64}", pin.get("alpine", "")):
            raise Failure("missing-container-pin")
        names = ["orchestella-accept-" + self.job + suffix for suffix in ("-hello", "-net", "-vol", "-port")]
        volume = self.private_dir(self.home + "/.local/share/orchestella/acceptance/" + self.job, uid, gid)
        marker = volume / "probe.txt"
        marker.write_text("orchestella-volume-acceptance\n")
        os.chmod(marker, 0o600)
        if not self.testing:
            os.chown(marker, uid, gid)
        try:
            self.as_user(["podman", "run", "--rm", "--name", names[0], "--network", "slirp4netns", "--pull", "missing", pin["hello"]], timeout=300, reason="container-run-failed")
            self.save(phase="container-dns-tls", container_run="verified")
            self.as_user(["podman", "run", "--rm", "--name", names[1], "--network", "slirp4netns", "--pull", "missing", pin["alpine"], "sh", "-ec", "nslookup example.com >/dev/null; wget -q -O /dev/null https://example.com/"], timeout=300, reason="container-network-failed")
            self.save(container_dns="verified", container_tls="verified", phase="container-volume")
            _, content = self.as_user(["podman", "run", "--rm", "--name", names[2], "--network", "none", "--pull", "never", "--volume", str(volume) + ":/probe:ro", pin["alpine"], "cat", "/probe/probe.txt"], timeout=60, reason="container-volume-failed")
            if content != "orchestella-volume-acceptance\n":
                raise Failure("container-volume-failed")
            self.save(container_volume="verified", phase="container-port")
            import socket
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
            self.as_user(["podman", "run", "--detach", "--name", names[3], "--network", "slirp4netns", "--pull", "never", "--publish", "127.0.0.1:%d:8080" % port,
                          pin["alpine"], "sh", "-ec", "mkdir -p /tmp/accept; printf orchestella-port-acceptance >/tmp/accept/index.html; exec httpd -f -p 8080 -h /tmp/accept"], timeout=60, reason="container-port-failed")
            deadline = time.monotonic() + 20
            while True:
                self.check_cancel()
                try:
                    status, _, body = self.http("GET", "/", port)
                    if status == 200 and body == b"orchestella-port-acceptance":
                        break
                except OSError:
                    pass
                if time.monotonic() >= deadline:
                    raise Failure("container-port-failed")
                time.sleep(0.1)
            self.save(container_port="verified")
        finally:
            # Remove only this job's probe containers, never user workloads.
            for name in names:
                self.as_user_cleanup(["podman", "rm", "--force", name])
            marker.unlink(missing_ok=True)
            volume.rmdir()
        self.check_cancel()
        self.save(state="ready", phase="rootless-run-verified", reason="none")

    def _wait_local_http_acceptance(self, port, failure_reason):
        deadline = time.monotonic() + 20
        while True:
            self.check_cancel()
            try:
                status, _, body = self.http("GET", "/", port)
                if status == 200 and body == b"orchestella-port-acceptance":
                    return
            except OSError:
                pass
            if time.monotonic() >= deadline:
                raise Failure(failure_reason)
            time.sleep(0.1)

    def docker_probe_image(self, pin, image):
        """Resolve the pinned OCI reference first. Never substitute a failed container."""
        self.save(phase="container-image")
        status, _ = self.run(["docker", "image", "inspect", image], timeout=15, required=False)
        if status == 0:
            return image, "oci-cache"
        try:
            status, output = self.run(["docker", "pull", image], timeout=60, required=False)
        except Failure as error:
            if error.reason != "command-timeout":
                raise
        else:
            if status == 0:
                return image, "oci-pull"
            # A different registry, a mutable tag, or ignoring failed integrity
            # checks would invalidate this probe. Only handle transport outages.
            detail = output.lower()
            if (any(word in detail for word in ("certificate", "x509", "digest mismatch", "signature", "unauthorized"))
                    or not any(word in detail for word in ("timeout", "timed out", "connection refused",
                                                           "network is unreachable", "no such host",
                                                           "context deadline exceeded", "connection reset"))):
                raise Failure("container-image-failed")
        fallback = pin.get("probe_rootfs")
        if (not isinstance(fallback, dict)
                or fallback.get("url") != "https://dl-cdn.alpinelinux.org/alpine/v3.22/releases/aarch64/alpine-minirootfs-3.22.2-aarch64.tar.gz"
                or not isinstance(fallback.get("size"), int) or not 1 <= fallback["size"] <= 8 << 20
                or not re.fullmatch("[0-9a-f]{64}", str(fallback.get("sha256", "")))):
            raise Failure("missing-container-pin")
        self.save(phase="container-rootfs")
        archive = self.verified_archive(fallback, "alpine-" + fallback["sha256"] + ".tar.gz", (), 90)
        # No tag is assigned, and only this job's transient import is removed.
        _, output = self.run(["docker", "image", "import", "--platform=linux/arm64",
                              "--message=orchestella-probe-" + self.job, str(archive)],
                             timeout=60, reason="container-import-failed", merge_stderr=False)
        imported = output.strip()
        if not re.fullmatch("sha256:[0-9a-f]{64}", imported):
            raise Failure("container-import-failed")
        return imported, "alpine-rootfs"

    def start_docker_engine(self):
        import socket
        self.run(["docker", "--version"], reason="docker-cli-unavailable")
        self.save(phase="docker-daemon", docker_cli="verified", **self.docker_runtime_reset())
        containerd_unit, docker_unit = UNITS[self.profile]
        self.unit_ctl(["start", containerd_unit], timeout=30, reason="containerd-start-failed")
        self.unit_ctl(["is-active", "--quiet", containerd_unit], timeout=5, reason="containerd-start-failed")
        self.unit_ctl(["start", docker_unit], timeout=45, reason="docker-daemon-unavailable")
        self.unit_ctl(["is-active", "--quiet", docker_unit], timeout=5, reason="docker-daemon-unavailable")
        _, output = self.run(["docker", "info", "--format", "{{json .}}"], timeout=30, reason="docker-daemon-unavailable")
        try:
            info = json.loads(output)
        except ValueError:
            raise Failure("docker-daemon-unavailable") from None
        if not isinstance(info, dict) or not info.get("ServerVersion"):
            raise Failure("docker-daemon-unavailable")
        self.save(docker_daemon="verified")
        if str(info.get("CgroupVersion", "")) != "2":
            raise Failure("cgroup-unavailable")
        security_options = [str(item) for item in (info.get("SecurityOptions") or [])]
        if not any("name=seccomp" in opt and "profile=unconfined" not in opt for opt in security_options):
            raise Failure("docker-seccomp-unavailable")
        driver = str(info.get("Driver", "") or "unverified")
        if driver not in ("overlay2", "overlayfs"):
            self.save(docker_storage=driver)
            raise Failure("docker-storage-degraded")
        self.save(container_info="verified", docker_seccomp="verified", docker_storage=driver,
                  docker_cgroup="v2", phase="container-run")
        pin = self.inputs().get("docker_engine", {})
        image = pin.get("alpine", "")
        if not re.fullmatch(r"docker\.io/library/alpine@sha256:[0-9a-f]{64}", image):
            raise Failure("missing-container-pin")
        dns_name = str(pin.get("dns_name", "") or "example.com")
        tls_url = str(pin.get("tls_url", "") or "https://example.com/")
        if not re.fullmatch(r"[A-Za-z0-9.-]+", dns_name) or not re.fullmatch(r"https://[A-Za-z0-9./:_-]+", tls_url):
            raise Failure("missing-container-pin")
        names = ["orchestella-docker-accept-" + self.job + suffix for suffix in ("-run", "-net", "-vol-w", "-vol-r", "-port")]
        vol_name = "orchestella-docker-vol-" + self.job
        image, source = self.docker_probe_image(pin, image)
        try:
            self.save(phase="container-run", docker_probe_source=source)
            _, limits = self.run(["docker", "run", "--rm", "--pull=never", "--name", names[0], "--memory=64m", "--pids-limit=32",
                      image, "sh", "-ec", "cat /sys/fs/cgroup/memory.max /sys/fs/cgroup/pids.max"],
                     timeout=300, reason="container-run-failed", merge_stderr=False)
            if limits.split() != ["67108864", "32"]:
                raise Failure("container-limits-failed")
            self.save(phase="container-dns-tls", container_run="verified")
            # Separate DNS and HTTPS/TLS inside the default-bridge container so a
            # failed probe records which layer failed before cleanup stops dockerd.
            # Bound each wget attempt (-T 20) and allow a single retry ONLY on
            # explicit transient transport/TLS EOF resets; certificate/TLS alert
            # errors and all other failures fail immediately without retry.
            net_probe = (
                "if ! nslookup \"$1\" >/dev/null 2>&1; then exit 11; fi; "
                "printf 'ORCHESTELLA_CONTAINER_DNS=verified\\n'; "
                "if err=\"$(wget -T 20 -O /dev/null \"$2\" 2>&1)\"; then exit 0; fi; "
                "err_lc=\"$(printf '%s' \"$err\" | LC_ALL=C tr 'A-Z' 'a-z')\"; "
                "case \"$err_lc\" in "
                "*certificate*|*'verify failed'*|*'hostname mismatch'*|*'bad cert'*|*x509*|*'unknown ca'*|*'tls'*'alert'*|*'ssl'*'alert'*) exit 12 ;; "
                "esac; "
                "case \"$err_lc\" in "
                "*'unexpected eof'*|*'connection reset by peer'*|*'connection reset'*|*'broken pipe'*|*'short read'*) ;; "
                "*) exit 12 ;; "
                "esac; "
                "sleep 1; "
                "if ! wget -T 20 -O /dev/null \"$2\" >/dev/null 2>&1; then exit 12; fi"
            )
            rc, net_output = self.run(
                ["docker", "run", "--rm", "--name", names[1], image, "sh", "-ec",
                 net_probe, "w0104-net", dns_name, tls_url],
                timeout=300, required=False,
            )
            if rc != 0:
                dns_verified = "ORCHESTELLA_CONTAINER_DNS=verified" in net_output.splitlines()
                self.save(
                    phase="container-tls" if dns_verified else "container-dns",
                    container_dns="verified" if dns_verified else "unverified",
                    container_tls="unverified",
                )
                raise Failure("container-network-failed")
            self.save(container_dns="verified", container_tls="verified", phase="container-volume")
            self.run(["docker", "volume", "create", vol_name], timeout=30, reason="container-volume-failed")
            self.run(["docker", "run", "--rm", "--name", names[2], "--network", "none", "-v", vol_name + ":/probe",
                      image, "sh", "-ec", "printf orchestella-docker-volume-acceptance\\\\n >/probe/probe.txt"],
                     timeout=60, reason="container-volume-failed")
            _, content = self.run(["docker", "run", "--rm", "--name", names[3], "--network", "none", "-v", vol_name + ":/probe:ro",
                                   image, "cat", "/probe/probe.txt"], timeout=60, reason="container-volume-failed",
                                  merge_stderr=False)
            if content != "orchestella-docker-volume-acceptance\n":
                raise Failure("container-volume-failed")
            self.save(container_volume="verified", phase="container-port")
            with socket.socket() as reservation:
                reservation.bind(("127.0.0.1", 0))
                port = reservation.getsockname()[1]
            self.run(["docker", "run", "--detach", "--name", names[4], "--publish", "127.0.0.1:%d:8080" % port,
                      image, "sh", "-ec",
                      "printf '%s\\n' '#!/bin/sh' 'IFS= read -r _ || :' 'printf \"HTTP/1.0 200 OK\\r\\nContent-Length: 27\\r\\n\\r\\norchestella-port-acceptance\"' >/tmp/h.sh && chmod 0755 /tmp/h.sh && exec nc -ll -p 8080 -e /tmp/h.sh"],
                     timeout=60, reason="container-port-failed")
            self._wait_local_http_acceptance(port, "container-port-failed")
            self.save(container_port="verified")
        finally:
            # A timed-out CLI still raises even with required=False. Attempt all
            # cleanups and preserve the original probe or cancellation failure.
            cleanup = [["docker", "rm", "--force", name] for name in names]
            cleanup.append(["docker", "volume", "rm", "--force", vol_name])
            if source == "alpine-rootfs":
                cleanup.append(["docker", "image", "rm", image])
            cleanup_failure = None
            for command in cleanup:
                try:
                    rc, _ = self.run(command, timeout=10, required=False, cancellable=False)
                    if rc and command[1] == "image":
                        cleanup_failure = cleanup_failure or Failure("container-cleanup-failed")
                except (Failure, OSError) as error:
                    cleanup_failure = cleanup_failure or error
            if cleanup_failure and sys.exc_info()[0] is None:
                raise cleanup_failure
        self.check_cancel()
        self.save(state="ready", phase="docker-engine-verified", reason="none")

    def as_user_cleanup(self, args):
        uid, _ = self.user()
        return self.run(["runuser", "--user", self.username, "--", "env", "HOME=" + self.home, "XDG_RUNTIME_DIR=/run/user/%d" % uid, *args],
                        timeout=10, required=False, cancellable=False)

    def docker_runtime_reset(self):
        return {
            "docker_probe_source": "none",
            "docker_daemon": "unverified",
            "docker_seccomp": "unverified",
            "docker_storage": "unverified",
            "docker_cgroup": "unverified",
            "container_info": "unverified",
            "container_run": "unverified",
            "container_dns": "unverified",
            "container_tls": "unverified",
            "container_volume": "unverified",
            "container_port": "unverified",
        }

    def desktop_graphics_reset(self):
        default_renderer = "pixman" if self.profile == "desktop-labwc" else "none"
        return {
            "renderer": default_renderer,
            "compositor_renderer": default_renderer,
            "gl_version": "",
            "vk_api_version": "",
            "hardware_accelerated": False,
            "fallback_reason": "",
            "compositor_fallback_reason": "",
            "blender_gl43_supported": False,
            "blender_vk12_supported": False,
        }

    def stop_profile(self):
        stop_units = list(reversed(UNITS[self.profile]))
        if self.profile == "docker-engine":
            stop_units = ["docker.socket", *stop_units]
        for unit in stop_units:
            self.unit_ctl(["stop", unit], timeout=10, required=False, cancellable=False)
            rc, _ = self.unit_ctl(["is-active", "--quiet", unit], timeout=2, required=False, cancellable=False)
            if rc == 0:
                raise Failure("service-stop-failed")
        uid, _ = self.user()
        if self.profile == "desktop-labwc":
            self.unit_ctl(["stop", DESKTOP_AUDIO_USER_UNIT], timeout=10, required=False, cancellable=False)
            for name in ("wayvnc.sock", "desktop-clients.json"):
                self.path("/run/user/%d/orchestella/%s" % (uid, name)).unlink(missing_ok=True)
            if self.is_uml_runtime():
                fifo = self.path("/run/orchestella/clipboard-inbound.fifo")
                if not fifo.is_symlink() and fifo.is_fifo():
                    fifo.unlink(missing_ok=True)
            self.save(resize_width=0, resize_height=0, resize_scale=0.0)
        elif self.profile == "code-server":
            # Any remaining listener is reported; do not kill a foreign process.
            if self.port_open(self.code_port()) or self.listener_present("192.168.127.15", 18080):
                raise Failure("listener-still-present")
            self.path("/run/user/%d/orchestella/code-server-relay.json" % uid).unlink(missing_ok=True)

    def _apply_wlr_randr(self, width, height, scale):
        rc, _ = self.as_user(
            ["wlr-randr", "--output", "HEADLESS-1", "--custom-mode", "%dx%d@60Hz" % (width, height), "--scale", str(scale)],
            timeout=2, required=False,
        )
        if rc != 0:
            self.as_user(
                ["wlr-randr", "--output", "HEADLESS-1", "--custom-mode", "%dx%d" % (width, height), "--scale", str(scale)],
                timeout=2, reason="resize-unavailable",
            )

    def resize(self):
        import math
        current = self.state()
        if self.profile != "desktop-labwc" or current["state"] not in ("awaiting-frame", "ready"):
            raise Failure("desktop-not-running")
        try:
            width, height = int(self.options.arguments[0]), int(self.options.arguments[1])
            scale = float(self.options.arguments[2])
        except ValueError:
            raise Failure("invalid-display-size") from None
        if (not 100 <= width <= 4096 or not 100 <= height <= 4096
                or width * height > 4194304 or width % 2 != 0 or height % 2 != 0
                or not math.isfinite(scale) or not 0.1 <= scale <= 5):
            raise Failure("invalid-display-size")
        active = self.units_active(self.profile, timeout=0.6)
        if all(active):
            if (current["state"] in ("awaiting-frame", "ready")
                    and current.get("capture") == "verified"
                    and current.get("generation") == current.get("capture_generation")
                    and current.get("resize_width") == width
                    and current.get("resize_height") == height
                    and current.get("resize_scale") == scale
                    and current.get("verified_boot") == self.boot_id()):
                return self.public(current)
            if self.live_job(self.job_owner(allow_corrupt=True)):
                raise Failure("busy")
            self._apply_wlr_randr(width, height, scale)
            new_generation = os.urandom(16).hex()
            self.job = new_generation
            try:
                self.capture_desktop(
                    save_intermediate=False,
                    require_idle_job=True,
                    extra_updates={
                        "state": "awaiting-frame",
                        "phase": "host-frame-confirmation",
                        "reason": "awaiting-host-frame",
                        "generation": new_generation,
                        "resize_width": width,
                        "resize_height": height,
                        "resize_scale": scale,
                    },
                )
            finally:
                self.job = None
            return self.public(self.state())
        if active[0]:
            self._apply_wlr_randr(width, height, scale)
        state, _ = self.launch("start")
        return state

    def job_owner(self, allow_corrupt=False):
        lock = self.directory / "install.lock"
        owner_file = lock / "owner.json"
        if lock.is_symlink() or owner_file.is_symlink():
            raise Failure("unsafe-state-directory")
        try:
            return read_json(owner_file, {})
        except Failure as error:
            if allow_corrupt and error.reason in ("corrupt-state", "oversized-state"):
                return {}
            raise

    def _remove_lock_dir(self, lock):
        if lock.is_symlink():
            raise Failure("unsafe-state-directory")
        if not lock.exists():
            return
        if not lock.is_dir():
            raise Failure("unsafe-state-directory")
        for child in lock.iterdir():
            if child.is_symlink() or child.is_dir():
                raise Failure("unsafe-state-directory")
            child.unlink(missing_ok=True)
        lock.rmdir()

    def clean_stale_lock(self):
        lock = self.directory / "install.lock"
        if lock.is_symlink() or (lock.exists() and not lock.is_dir()):
            raise Failure("unsafe-state-directory")
        if lock.exists():
            if self.live_job(self.job_owner(allow_corrupt=True)):
                raise Failure("busy")
            self._remove_lock_dir(lock)

    def live_job(self, owner):
        return isinstance(owner, dict) and owner.get("pid") and owner.get("identity") is not None and process_identity(owner["pid"]) == owner["identity"]

    def launch(self, operation):
        self.distro()
        if operation == "start" and not self.state()["installed"]:
            raise Failure("not-installed")
        if operation == "start" and self.state().get("user") != self.username:
            raise Failure("profile-identity-action-required")
        with self.mutex():
            owner = self.job_owner(allow_corrupt=True)
            if self.live_job(owner):
                if owner.get("profile") == self.profile and owner.get("operation") == operation:
                    return self.public(), 0
                raise Failure("busy")
            self.clean_stale_lock()
            lock = self.directory / "install.lock"
            initial = self.state()
            lock.mkdir(mode=0o700)
            process = None
            try:
                job = os.urandom(16).hex()
                state = dict(initial)
                state.update(state="installing" if operation == "install" else "starting", phase=operation, reason="none", job_id=job,
                             generation=job if operation == "start" else initial["generation"] if operation in ("expose", "unexpose") else "none", operation=operation, state_boot=self.boot_id(), updated_at=int(time.time()))
                if operation in ("start", "stop"):
                    state.update(capture="unverified", protocols="unverified", health="unverified", authenticationConfigured=False,
                                 resize_width=0, resize_height=0, resize_scale=0.0)
                atomic_json(self.directory / (self.profile + ".json"), state)
                args = [sys.executable, "-B", str(Path(__file__).resolve())]
                if self.testing:
                    args.extend(["--test-root", str(self.root), "--test-runner", self.runner])
                args.extend(["--worker", "--job-id", job, operation, self.profile])
                process = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True,
                                           env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
                owner = {"pid": process.pid, "identity": process_identity(process.pid), "job_id": job, "profile": self.profile, "operation": operation}
                atomic_json(lock / "owner.json", owner)
            except BaseException as error:
                if process is not None:
                    self.terminate(process)
                (lock / "owner.json").unlink(missing_ok=True)
                lock.rmdir()
                try:
                    atomic_json(self.directory / (self.profile + ".json"), initial)
                except OSError:
                    pass  # The old or incomplete state is never promoted to ready.
                if isinstance(error, OSError):
                    raise Failure("disk-full" if error.errno == errno.ENOSPC else "job-launch-failed") from None
                raise
        return self.public(state), 0

    def worker(self):
        self.job = self.options.job_id
        try:
            # Parent holds command mutex until it has published the child's PID.
            with self.mutex():
                owner = self.job_owner()
                if owner.get("job_id") != self.job or owner.get("pid") != os.getpid():
                    raise Failure("stale-job")
            self.check_cancel()
            if self.options.action == "install":
                self.distro()
                if self.profile == "code-server":
                    self.code_pin()
                self.wait_baseline()
                self.ensure_disk()
                if self.state()["installed"]:
                    self.stop_profile()
                if not (self.state()["installed"] and self.managed_editor() and self.upgrade_editor()):
                    self.signed_packages()
                    self.save(phase="configuration")
                    self.configure()
                    if self.profile == "code-server":
                        self.install_code()
                self.check_cancel()
                self.save(state="installed", installed=True, phase="complete", units_version=self.inputs()["units_version"], user=self.username, reason="none",
                          input_sha256=self.code_pin()["sha256"] if self.profile == "code-server" else "none")
            elif self.options.action == "start":
                # W02·04: re-verify and refresh the persisted package versions on
                # every start so old disks gain version display via a recoverable
                # guest-side (re)verification, never a forced rebuild.
                self.save(versions=self.installed_packages())
                self.runtime()
                self.start_profile()
            elif self.options.action == "stop":
                self.stop_profile()
                self.save(state="installed" if self.state()["installed"] else "planned", phase="stopped", reason="none", generation="none", health="unverified", capture="unverified", authenticationConfigured=False, guest_relay=False, guest_relay_address="none", guest_relay_port=0, audio_relay="unverified", audio_relay_reason="none",
                          **self.docker_runtime_reset(), **self.desktop_graphics_reset())
            elif self.options.action in ("expose", "unexpose"):
                self.relay_profile(self.options.action == "expose")
        except (Failure, OSError, ValueError, KeyError) as error:
            if self.options.action in ("start", "stop"):
                try:
                    self.stop_profile()
                except (Failure, OSError):
                    pass
            if self.options.action == "expose":
                try:
                    self.relay_profile(False)
                except (Failure, OSError):
                    pass
            reason = error.reason if isinstance(error, Failure) else "disk-full" if isinstance(error, OSError) and error.errno == errno.ENOSPC else "io-failed"
            extra_reset = self.desktop_graphics_reset() if self.options.action in ("start", "stop") and self.profile == "desktop-labwc" else {}
            self.save(state="cancelled" if reason == "cancelled" else "failed", phase="stopped" if reason == "cancelled" else self.state()["phase"], reason=reason, health="unverified", capture="unverified", **extra_reset)
        finally:
            with self.mutex():
                owner = self.job_owner()
                if owner.get("job_id") == self.job:
                    (self.directory / "install.lock/owner.json").unlink(missing_ok=True)
                    (self.directory / "install.lock").rmdir()
            (self.directory / (self.job + ".cancel")).unlink(missing_ok=True)
        return self.public(), 0

    def command(self):
        action = self.options.action
        if action not in ("stop", "cancel", "unexpose"):
            if self.is_uml_runtime() and action in ("install", "probe", "status", "recover"):
                marker = self.path(IDENTITY_FILE)
                if marker.exists() or marker.is_symlink():
                    try:
                        self.user()
                    except Failure as error:
                        if error.reason != "ordinary-user-missing":
                            raise
            else:
                self.user()
        if self.options.worker:
            return self.worker()
        if action == "status":
            # launch publishes state and owner under the same mutex; observe/reconcile that pair atomically.
            with self.mutex():
                state = self.state()
                changed = False
                current_boot = self.boot_id()
                job_running = self.live_job(self.job_owner(allow_corrupt=True))
                if state["state"] in ("awaiting-frame", "ready") and state.get("verified_boot") != current_boot:
                    extra_phase = {"phase": "stopped"} if self.profile == "docker-engine" else {}
                    state.update(state="installed", reason="restart-required", generation="none", health="unverified", capture="unverified", authenticationConfigured=False, guest_relay=False, audio_relay="unverified", audio_relay_reason="none",
                                 state_boot=current_boot, **extra_phase, **self.docker_runtime_reset(), **self.desktop_graphics_reset())
                    changed = True
                if (self.profile == "docker-engine" and state["state"] in ("failed", "cancelled") and state["installed"]
                        and not job_running and state.get("state_boot") is not None
                        and state.get("state_boot") != current_boot):
                    state.update(state="installed", phase="stopped", reason="none", generation="none",
                                 state_boot=current_boot, **self.docker_runtime_reset())
                    changed = True
                if state["state"] in ("installing", "starting") and not job_running:
                    state.update(state="failed", reason="interrupted", phase="recovery-required", state_boot=current_boot)
                    self.clean_stale_lock()
                    changed = True
                elif state["state"] == "failed" and state.get("phase") == "recovery-required" and not job_running:
                    self.clean_stale_lock()
                if changed:
                    state["updated_at"] = int(time.time())
                    atomic_json(self.directory / (self.profile + ".json"), state)
                pre_probe = self._reconcile_token(state)
            if self.profile == "docker-engine" and state["installed"] and not job_running:
                if state["state"] == "failed" and (
                        state.get("reason") in ("docker-daemon-unavailable", "containerd-start-failed", "service-not-active")
                        or state.get("state_boot") is None):
                    if all(self.units_active(self.profile, timeout=0.7)):
                        state = self._reconcile_if_unchanged(
                            pre_probe, state="installed", phase="service-active", reason="none",
                            generation="none", **self.docker_runtime_reset(),
                        )
                elif state["state"] == "installed" and state.get("phase") in ("complete", "stopped", "service-active", "docker-engine-verified"):
                    units_up = all(self.units_active(self.profile, timeout=0.7))
                    target_phase = "service-active" if units_up else ("complete" if state.get("phase") == "complete" else "stopped")
                    if state.get("phase") != target_phase:
                        state = self._reconcile_if_unchanged(pre_probe, phase=target_phase)
            if state["state"] == "ready" and self.profile == "code-server":
                import hashlib
                ready_probe = self._reconcile_token(state)
                try:
                    self.credentials()
                    if hashlib.sha256(self.path(self.home + "/.config/code-server/config.yaml").read_bytes()).hexdigest() != state.get("config_sha256"):
                        raise Failure("auth-unverified")
                except (Failure, OSError):
                    state = self._reconcile_if_unchanged(ready_probe, state="failed", reason="auth-unverified",
                                                         authenticationConfigured=False, health="unverified")
                else:
                    state = self._code_status(state, ready_probe)
            if state["state"] in ("awaiting-frame", "ready") and self.profile in ("desktop-labwc", "docker-engine"):
                ready_probe = self._reconcile_token(state)
                if not all(self.units_active(self.profile, timeout=0.7)):
                    unit_reason = "docker-daemon-unavailable" if self.profile == "docker-engine" else "service-not-active"
                    extra_reset = self.docker_runtime_reset() if self.profile == "docker-engine" else (self.desktop_graphics_reset() if self.profile == "desktop-labwc" else {})
                    state = self._reconcile_if_unchanged(ready_probe, state="failed", reason=unit_reason, health="unverified", capture="unverified", **extra_reset)
            if self.profile == "code-server" and state.get("guest_relay"):
                rc, _ = self.run(["systemctl", "is-active", "--quiet", UNITS[self.profile][1]], timeout=0.5, required=False)
                relay_live = not rc and self.listener_present("192.168.127.15", 18080)
                if state["state"] != "ready" or not relay_live:
                    if state["state"] != "ready":
                        self.run(["systemctl", "stop", UNITS[self.profile][1]], timeout=0.5, required=False)
                    uid, _ = self.user()
                    self.path("/run/user/%d/orchestella/code-server-relay.json" % uid).unlink(missing_ok=True)
                    state = self.save(guest_relay=False, guest_relay_address="none", guest_relay_port=0,
                                      reason="guest-relay-unavailable" if state["state"] == "ready" else state["reason"])
            if self.profile == "desktop-labwc":
                # See the audio result and start-job owner from the same
                # publication, even if the worker settled during video probes.
                with self.mutex():
                    return self.public(), 0
            # A failed installation or interrupted operation is more specific
            # than its pre-existing, still unmodified service template.
            if state["installed"] and state["state"] in ("installed", "ready") and not job_running and self.managed_editor():
                _, current, expected, _ = self.editor_unit()
                if current != expected:
                    state = dict(state, state="failed", phase="recovery-required", reason="editor-upgrade-required",
                                 generation="none", health="unverified", authenticationConfigured=False)
                else:
                    state = dict(state, editor_unit_current=True)
            return self.public(state), 0
        if action == "probe":
            metadata = self.distro()
            if self.profile == "code-server":
                self.code_pin()
            previous_action = self.options.action
            self.options.action = "status"
            try:
                result, _ = self.command()
            finally:
                self.options.action = previous_action
            if self.profile == "desktop-labwc" and result["state"] not in ("awaiting-frame", "ready"):
                result.update(self._desktop_graphics_state_fields(self.probe_desktop_graphics()))
            desktop_backend = "labwc-headless-" + str(result.get("compositor_renderer") or "pixman")
            result.update(metadata, selectable=True, runtime_verified=result["state"] == "ready", packages=",".join(PACKAGES[self.profile]),
                          minimum_disk_free_bytes={"desktop-labwc": 700 << 20, "podman": 600 << 20, "code-server": 1800 << 20, "docker-cli": 400 << 20, "docker-engine": 1500 << 20}[self.profile],
                          recommended_ram_bytes={"desktop-labwc": 1024 << 20, "podman": 1024 << 20, "code-server": 1024 << 20, "docker-cli": 256 << 20, "docker-engine": 1024 << 20}[self.profile],
                          backend=desktop_backend if self.profile == "desktop-labwc" else "rootless-slirp4netns" if self.profile == "podman" else "local-service" if self.profile == "code-server" else "dockerd-systemd" if self.profile == "docker-engine" else "cli-only",
                          research_status="signed-packages-and-fixed-inputs", resource_estimate="planning-budget-not-measured")
            if self.managed_editor():
                result["editor_scoped"] = result["state"] == "ready" and result.get("editor_data_version") == 1
            return result, 0
        if action in ("expose", "unexpose"):
            if self.profile != "code-server":
                raise Failure("unsupported-action")
            if action == "expose":
                try:
                    self.credentials()
                except Failure:
                    raise Failure("auth-unverified") from None
                if self.state()["state"] != "ready" or not self.state().get("authenticationConfigured"):
                    raise Failure("auth-unverified")
            return self.launch(action)
        if action in ("install", "start", "stop"):
            current = self.state()
            if action == "install" and current["state"] in ("installed", "ready", "awaiting-frame") and current["installed"]:
                try:
                    current_user = self.username
                except Failure:
                    current_user = None
                needs_scope = False
                if self.managed_editor():
                    _, existing, expected, _ = self.editor_unit()
                    needs_scope = existing != expected
                if not needs_scope and current_user is not None and current.get("user") == current_user and current["units_version"] == self.inputs()["units_version"] and (self.profile != "code-server" or current.get("input_sha256") == self.code_pin()["sha256"]):
                    return self.public(), 0
            if action == "start" and current["state"] in ("ready", "awaiting-frame") and current.get("user") == self.username and current.get("verified_boot") == self.boot_id():
                if self.profile == "code-server":
                    import hashlib
                    self.credentials()
                    running = self.code_current(current) and hashlib.sha256(self.path(self.home + "/.config/code-server/config.yaml").read_bytes()).hexdigest() == current.get("config_sha256")
                else:
                    running = all(self.units_active(self.profile, timeout=0.6))
                if running:
                    return self.public(), 0
            if action == "stop":
                if current["state"] == "planned":
                    return self.public(), 0
                owner = self.job_owner(allow_corrupt=True)
                if self.live_job(owner):
                    if owner.get("profile") != self.profile:
                        raise Failure("busy")
                    atomic_json(self.directory / (owner["job_id"] + ".cancel"), {"cancel": True})
                    return self.public(self.save(state="cancelled", reason="cancelled", phase="cancelling")), 0
            return self.launch(action)
        if action == "cancel":
            owner = self.job_owner()
            if self.live_job(owner) and owner.get("profile") == self.profile:
                atomic_json(self.directory / (owner["job_id"] + ".cancel"), {"cancel": True})
                return self.public(self.save(state="cancelled", reason="cancelled", phase="cancelling")), 0
            return self.public(), 0
        if action == "confirm-frame":
            state = self.state()
            if self.profile != "desktop-labwc" or not self.options.generation or state["generation"] != self.options.generation or state.get("verified_boot") != self.boot_id():
                raise Failure("stale-frame")
            if state["state"] not in ("awaiting-frame", "ready") or state["capture"] != "verified" or state["protocols"] != "verified":
                raise Failure("capture-unverified")
            # DW-08: only the display chain (compositor, wayvnc, display relay) is a
            # required dependency here; the audio relay is reported through its own
            # state fields and must never hold awaiting-frame/ready hostage. The
            # stale-generation/mutex commit proof below is unchanged.
            if not all(self.units_active(self.profile, timeout=0.6)):
                raise Failure("service-not-active")
            with self.mutex():
                # Service probes above may race STOP/CANCEL/RESIZE. Commit the same proof only.
                current = self.state()
                owner = self.job_owner()
                cancelled = owner.get("job_id") and (self.directory / (owner["job_id"] + ".cancel")).exists()
                if (current["generation"] != self.options.generation or current.get("capture_generation") != self.options.generation
                        or current.get("verified_boot") != self.boot_id() or current["state"] not in ("awaiting-frame", "ready")
                        or current["capture"] != "verified" or current["protocols"] != "verified" or cancelled):
                    raise Failure("stale-frame")
                if self.live_job(owner) and owner.get("profile") == self.profile and (owner.get("operation") != "start" or owner.get("job_id") != self.options.generation):
                    raise Failure("busy")
                current.update(state="ready", phase="complete", reason="none", updated_at=int(time.time()))
                atomic_json(self.directory / (self.profile + ".json"), current)
            return self.public(current), 0
        if action == "resize":
            return self.resize(), 0
        if action == "recover":
            with self.mutex():
                if self.live_job(self.job_owner(allow_corrupt=True)):
                    raise Failure("busy")
                self.clean_stale_lock()
                state = self.state()
                job_id = state.get("job_id")
                if isinstance(job_id, str) and re.fullmatch("[0-9a-f]{32}", job_id):
                    (self.directory / (job_id + ".cancel")).unlink(missing_ok=True)
                if state["state"] in ("failed", "cancelled", "installing", "starting") or state.get("phase") == "recovery-required":
                    state.update(state="installed" if state["installed"] else "planned",
                                 phase="recovered", reason="none", job_id="none",
                                 updated_at=int(time.time()))
                    atomic_json(self.directory / (self.profile + ".json"), state)
                return self.public(state), 0
        raise Failure("unknown-action")


def parse():
    opts = {"test_root": None, "test_runner": None, "format": "json", "worker": False, "job_id": None}
    positional = []
    args = sys.argv[1:]
    index = 0
    while index < len(args):
        token = args[index]
        if token == "--":
            positional.extend(args[index + 1:])
            break
        if token == "--worker":
            opts["worker"] = True
            index += 1
            continue
        if token.startswith("--"):
            if "=" in token:
                key, val = token.split("=", 1)
            else:
                if index + 1 >= len(args):
                    raise Failure("malformed-command")
                key, val = token, args[index + 1]
                index += 1
            if key == "--test-root":
                opts["test_root"] = val
            elif key == "--test-runner":
                opts["test_runner"] = val
            elif key == "--format":
                if val not in ("json", "kv"):
                    raise Failure("malformed-command")
                opts["format"] = val
            elif key == "--job-id":
                opts["job_id"] = val
            else:
                raise Failure("malformed-command")
            index += 1
            continue
        positional.append(token)
        index += 1
    if len(positional) < 2:
        raise Failure("malformed-command")
    value = SimpleNamespace(
        test_root=opts["test_root"],
        test_runner=opts["test_runner"],
        format=opts["format"],
        worker=opts["worker"],
        job_id=opts["job_id"],
        action=positional[0],
        profile=positional[1],
        arguments=positional[2:],
        generation=None,
    )
    value.generation = value.arguments[0] if value.action == "confirm-frame" and len(value.arguments) == 1 else None
    if value.action == "confirm-frame" and len(value.arguments) != 1 or value.action == "resize" and len(value.arguments) != 3 or value.action not in ("confirm-frame", "resize") and value.arguments:
        raise Failure("malformed-command")
    if value.worker and (value.action not in ("install", "start", "stop", "expose", "unexpose") or not re.fullmatch("[0-9a-f]{32}", value.job_id or "")):
        raise Failure("malformed-command")
    return value


def safe_error(profile, reason):
    # Fixed schema even when state/owner storage is unavailable; never claim an unobserved job stopped.
    return {"version": 1, "profile": profile, "state": "failed", "installed": False,
            "reason": reason, "phase": "error", "generation": "none", "job_active": False,
            "job_active_verified": False, "capture": "unverified", "protocols": "unverified",
            "health": "unverified", "exposed": False, "authenticationConfigured": False,
            "input": {"keyboard": False, "unicodeText": False, "pointer": False}}


def emit(result, output_format="json"):
    if output_format == "kv":
        line = " ".join(key + "=" + str(value).lower() if isinstance(value, bool) else key + "=" + str(value)
                        for key, value in sorted(result.items()) if isinstance(value, (str, int, bool)))
    else:
        line = json.dumps(result, separators=(",", ":"), ensure_ascii=True)
    if len(line.encode()) + 1 > MAX_LINE or "\n" in line:
        line = json.dumps(safe_error("none", "response-too-large"), separators=(",", ":"))
    print(line, flush=True)


def main():
    options = None
    controller = None
    try:
        options = parse()
        if options.profile not in PROFILES:
            raise Failure("unknown-profile")
        if options.action not in ACTIONS:
            raise Failure("unknown-action")
        if options.generation is not None and (options.action != "confirm-frame" or not re.fullmatch("[0-9a-f]{32}", options.generation)):
            raise Failure("invalid-generation")
        controller = Controller(options)
        result, code = controller.command()
    except (Failure, OSError) as error:
        reason = error.reason if isinstance(error, Failure) else ("disk-full" if error.errno == errno.ENOSPC else "io-failed")
        try:
            result = controller.public() if controller else safe_error(options.profile if options else "none", reason)
        except (Failure, OSError, ValueError, KeyError, TypeError):
            result = safe_error(options.profile if options else "none", reason)
        result.update(state="failed", reason=reason, authenticationConfigured=False, input={"keyboard": False, "unicodeText": False, "pointer": False})
        if reason in ("ordinary-user-action-required", "ordinary-user-missing", "unsafe-ordinary-user", "unsafe-instance-identity", "profile-identity-action-required"):
            result["phase"] = "action-required"
        code = 1
    except (SystemExit, ValueError, KeyError, TypeError):
        result = safe_error("none", "malformed-command")
        code = 1
    emit(result, options.format if options else "json")
    return code


if __name__ == "__main__":
    sys.exit(main())
