# SPDX-License-Identifier: GPL-3.0-or-later
import io
import json
import os
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import niri_dms_session as session


@unittest.skipUnless(sys.platform.startswith("linux") and os.geteuid() != 0,
                     "launch as a normal Linux user")
class DesktopLaunchTest(unittest.TestCase):
    """Exercise the real launcher and client helper against local stand-ins."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.script = self.root / "niri_dms_session.py"
        shutil.copyfile(session.__file__, self.script)
        (self.root / "niri_gles_probe.py").write_text(
            'import sys\nprint("[uml-vk] device=integrated", file=sys.stderr)\n'
            'print("probe renderer=bridge\\nprobe clear=ok\\nprobe texture=32\\nprobe exit=ok")\n',
            encoding="utf-8")
        for name in ("parent", "nested"):
            sock = socket.socket(socket.AF_UNIX)
            self.addCleanup(sock.close)
            sock.bind(str(self.root / name))
        (self.root / "bin").mkdir()
        self.tool("vulkaninfo", 'echo "deviceType = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU\n'
                                f'deviceName = {session.BRIDGE}"')
        # Skip the glibc wrapper when simulating readback. Never load a library.
        self.tool("dbus-run-session", """
shift
if test "$2" = --library-path; then test "$GALLIUM_DRIVER" = zink; shift 3; fi
exec "$@"
""")
        # End the synthetic session only once the launcher has seen both surfaces.
        self.tool("wlrctl", """
if test "$2" = fullscreen; then touch "$OE_SESSION/fitted"
elif test -f "$OE_SESSION/ready"; then echo "niri: one"; fi
""")
        for name in ("foot", "dms"):
            self.tool(name, f'pwd > "$XDG_RUNTIME_DIR/{name}-cwd"; echo $$ > "$XDG_RUNTIME_DIR/{name}-pid"; '
                            f'echo {name} >> "$XDG_RUNTIME_DIR/events"; exec sleep 15')
        self.tool("niri", """
case "$1" in
  validate) exit 0 ;;
  msg) case "$3" in
    outputs) echo '{"winit":{"name":"winit"}}' ;;
    windows) if test -s "$XDG_RUNTIME_DIR/foot-pid"; then
      printf '[{"app_id":"orchestella-nested","pid":%s,"id":42,"is_focused":true}]' "$(cat "$XDG_RUNTIME_DIR/foot-pid")"
      else echo '[]'; fi ;;
    layers) if test "$SCENE" = partial; then echo '[]'; else echo '[{"namespace":"dms:bar"}]'; fi ;;
  esac; exit 0 ;;
esac
echo "$GALLIUM_DRIVER" >> "$XDG_RUNTIME_DIR/events"
test -z "$DISPLAY$WAYLAND_SOCKET" && test "$QT_QPA_PLATFORM" = wayland || exit 5
if test "$GALLIUM_DRIVER" = llvmpipe; then
  test -z "$VK_DRIVER_FILES$VK_ICD_FILENAMES$MESA_LOADER_DRIVER_OVERRIDE" || exit 6
  if test "$SCENE" = both-fail; then exit 8; fi
fi
shift 3
NIRI_SOCKET=private WAYLAND_DISPLAY=nested "$@" &
helper=$!
if test "$GALLIUM_DRIVER" = zink; then
  echo 'smithay::backend::winit: Window created window=77' >&2
  echo 'smithay::backend::winit: Winit backend: Wayland' >&2
  echo 'smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa"' >&2
  echo 'smithay::backend::renderer::gles: GL Renderer: "zink Orchestella Virtual Vulkan GPU (Host NDK)"' >&2
  echo 'INFO niri: IPC listening on: /run/user/1000/niri.wayland-1.77.sock' >&2
  case "$SCENE" in
    close) exit 0 ;;
    cancel) exit 130 ;;
    early|both-fail) sleep 0.2; echo '[uml-vk] submit=legacy timeline=1 result=-4' >&2; exit 1 ;;
  esac
  if test "$SCENE" = solo-duration; then
    echo '[uml-vk] device=integrated' >&2
    echo '[uml-vk] swapchain=wayland' >&2
    echo '[uml-vk] wayland=mixed' >&2
    echo '[uml-vk] perf2 win_frames=12 win_rpcs=36 win_bytes=8192 cum_rpcs=36 cum_bytes=8192 direct_sampled=0 direct=0 readback=12 copies=12 qp_n=12 qp_p50=1000 qp_p95=1500 qp_max=2000 disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=0' >&2
    sleep 30
    exit 0
  fi
  echo '[uml-vk] wayland=flat' >&2
  if test "$SCENE" = readback; then sleep 1; echo '[uml-vk] presenter=failed' >&2; exit 1; fi
  if test "$SCENE" = partial; then
    for i in $(seq 1 100); do grep -q dms "$XDG_RUNTIME_DIR/events" && break; sleep 0.05; done
    echo '[uml-vk] wayland=failed' >&2
    exit 1
  fi
fi
if test "$SCENE" = sw-duration; then
  echo 'smithay::backend::winit: Window created window=78' >&2
  echo 'smithay::backend::renderer::gles: GL Renderer: "llvmpipe (LLVM)"' >&2
  exec sleep 30
fi
for i in $(seq 1 100); do
  kill -0 "$helper" && ! test -e "$OE_SESSION/fitted" || break
  sleep 0.05
done
test -e "$OE_SESSION/fitted" || exit 7
if test "$SCENE" = late; then echo '[uml-vk] wayland=failed' >&2; fi
""")

    def tool(self, name, body):
        path = self.root / "bin" / name
        path.write_text("#!/bin/sh\nset -e\n" + body + "\n", encoding="utf-8")
        path.chmod(0o700)

    def launch(self, *args, **env):
        return subprocess.run([sys.executable, "-I", str(self.script), "--prefix", str(self.root), "--fit", *args],
                              env=dict(env, XDG_RUNTIME_DIR=str(self.root), WAYLAND_DISPLAY="parent",
                                       DISPLAY=":0", WAYLAND_SOCKET="4", VK_DRIVER_FILES="stale"),
                              capture_output=True, text=True, timeout=12)

    def test_disabled_gpu_can_start_one_software_desktop_only_on_request(self):
        result = self.launch("--driver", ORCHESTELLA_GPU_DISABLED="1")
        self.assertEqual(2, result.returncode)
        self.assertIn("GPU disabled", result.stderr)
        events = self.root / "events"
        self.assertFalse(events.exists())
        result = self.launch("--driver", "--fallback-software", ORCHESTELLA_GPU_DISABLED="1")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("GPU disabled", result.stderr)
        self.assertIn("Software mode", result.stdout)
        self.assertCountEqual(["llvmpipe", "foot", "dms"], events.read_text().splitlines())

    def test_software_full_session_uses_accessible_home_and_reports_both_children(self):
        result = self.launch("--mode", "full", "--duration", "1", "--run-id", "sw",
                             SCENE="sw-duration", HOME=str(self.root))
        self.assertEqual(result.returncode, 0, result.stderr)
        for name in ("foot", "dms"):
            self.assertEqual((self.root / (name + "-cwd")).read_text().strip(), str(self.root))
            self.assertIn(name + "_rc=-15", result.stdout)
        self.assertIn("window=78", result.stdout)
        self.assertIn("request=windows", result.stdout)
        self.assertIn("namespace=dms:bar", result.stdout)
        self.assertIn("reason=duration_completed group_gone=1 exit_cleanup_ok=1", result.stdout)

    def test_first_present_failure_opens_clients_once_even_with_a_roleless_egl_frame(self):
        library = self.root / "libniri_shm.so"
        icd = self.root / "libvulkan_orchestella.so"
        library.touch()
        icd.touch()
        for scene, flags, reason in (("early", [], "VK_ERROR_DEVICE_LOST"),
                                     ("readback", ["--readback", library, "--icd", icd], "presentation failed")):
            with self.subTest(scene=scene):
                result = self.launch("--driver", "--fallback-software", *flags, SCENE=scene)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn(reason, result.stderr)
                self.assertIn("Software mode", result.stdout)
                events = self.root / "events"
                order = events.read_text().splitlines()
                self.assertEqual(["zink", "llvmpipe"], order[:2])
                self.assertCountEqual(["foot", "dms"], order[2:])
                self.assertFalse(list(self.root.glob("oe-niri-*")))
                events.unlink()

    def test_no_restart_after_client_launch_even_before_the_bar_appears(self):
        for scene in ("normal", "partial", "late"):
            with self.subTest(scene=scene):
                result = self.launch("--driver", "--fallback-software", SCENE=scene)
                self.assertEqual(0 if scene == "normal" else 2, result.returncode, result.stderr)
                self.assertEqual(scene != "partial", "Niri=Zink" in result.stdout)
                if scene != "normal":
                    self.assertIn("presentation failed", result.stderr)
                events = self.root / "events"
                self.assertCountEqual(["zink", "foot", "dms"], events.read_text().splitlines())
                events.unlink()

    def test_close_before_first_frame_does_not_reopen_window(self):
        for scene in ("close", "cancel"):
            with self.subTest(scene=scene):
                result = self.launch("--driver", "--fallback-software", SCENE=scene)
                self.assertNotEqual(0, result.returncode)
                events = self.root / "events"
                self.assertEqual(["zink"], events.read_text().splitlines())
                events.unlink()

    def test_both_attempts_fail_without_a_third_launch(self):
        result = self.launch("--driver", "--fallback-software", SCENE="both-fail")
        self.assertEqual(2, result.returncode)
        self.assertIn("VK_ERROR_DEVICE_LOST", result.stderr)
        self.assertIn("Software desktop exited", result.stderr)
        self.assertEqual(["zink", "llvmpipe"], (self.root / "events").read_text().splitlines())

    def test_l3_solo_duration_auto_exits_and_emits_persistent_evidence_for_harness(self):
        import gfx_layered_harness as harness
        result = self.launch(
            "--driver", "--mode", "niri-only", "--duration", "1", "--run-id", "e2e_l3",
            SCENE="solo-duration",
        )
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("smithay::backend::renderer::gles: GL Renderer:", result.stdout)
        self.assertIn("Window created window=77", result.stdout)
        self.assertIn("[session-ipc] request=outputs outputs_ok=1", result.stdout)
        self.assertIn("[session-exit] mode=niri-only rc=0 run_id=e2e_l3", result.stdout)
        self.assertIn("reason=duration_completed", result.stdout)
        self.assertIn("group_gone=1 exit_cleanup_ok=1", result.stdout)
        self.assertEqual(harness.parse_layer_log("L3", result.stdout).status, "unverified")
        rep = harness.parse_layer_log(
            "L3", result.stdout, require_hw=True, exit_code=result.returncode, run_id="e2e_l3",
            interactive_evidence={"run_id": "e2e_l3", "window_id": "77", "screenshots": [
                {"run_id": "e2e_l3", "window_id": "77", "verified": True, "pixel_sha256": c * 64}
                for c in "ab"]},
        )
        self.assertEqual(rep.status, "unverified", rep.notes)
        self.assertEqual(rep.signals["visual_matches_expectation"], "unverified")
        self.assertEqual(rep.niri_backend, "gpu_hw")
        self.assertEqual(rep.session_mode, "niri-only")
        self.assertEqual(rep.window_id, "77")
        self.assertTrue(rep.ipc_listening)
        self.assertTrue(rep.ipc_response_ok)
        self.assertEqual(rep.frames_verified, 12)
        self.assertEqual(rep.distinct_frames, 12)


class NestedDesktopTest(unittest.TestCase):
    def test_full_session_waits_for_unfocused_onboarding_and_rechecks_at_exit(self):
        foot = {"id": 1, "pid": 77, "app_id": session.APP, "is_focused": True}
        bar = [{"namespace": "dms:bar"}]
        for title in ("Welcome", "What's New"):
            popup = {"app_id": "dev.duxlabs.shell", "title": title, "is_focused": False}
            self.assertFalse(session.ready([foot, popup], bar))
            self.assertTrue(session.ready([foot, dict(popup, app_id="other")], bar))
            self.assertTrue(session.ready([foot, dict(popup, title="Settings")], bar))
            with patch.object(session, "query", side_effect=[[foot, popup], bar, [foot], bar]), \
                    patch.object(session.time, "sleep") as pause:
                self.assertTrue(session.wait_for_clients(lambda: True, foot_pid=77))
                pause.assert_called_once()
            with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, OE_QA_FOOT_EOF="1"), \
                    patch.object(session, "query", return_value=[foot, popup]), \
                    patch.object(session, "_request_foot_eof") as send, patch.object(session, "stop"):
                for raw in (0, 230):
                    child = Mock(pid=77, returncode=raw)
                    shell = Mock(returncode=0)
                    child.poll.return_value = shell.poll.return_value = None
                    code = session._finish_clients(Path(directory), "full", 0, foot=child, dms=shell)
                    self.assertEqual(code, raw or 2)
                    self.assertEqual(session._read_duration_done(Path(directory)/"duration-done"), code)
                send.assert_not_called()

    def test_late_dms_prompt_fails_timed_session_even_without_automated_input(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(os.environ, {}, clear=True), \
                patch.object(session, "query") as query, patch.object(session, "stop"):
            foot, shell = Mock(returncode=0), Mock(returncode=0)
            foot.poll.return_value = shell.poll.return_value = None
            prompt = {"app_id": "dev.duxlabs.shell", "title": "Welcome"}
            for windows, expected in (([prompt], 2), (None, 2), ([dict(prompt, title="Settings")], 0)):
                query.return_value = windows
                self.assertEqual(session._finish_clients(Path(directory), "full", 0, foot=foot, dms=shell), expected)
            query.side_effect = subprocess.TimeoutExpired("niri", 4)
            self.assertEqual(session._finish_clients(Path(directory), "full", 0, foot=foot, dms=shell), 2)

    def test_qa_eof_requires_own_single_focused_foot_and_idle_shell(self):
        child = Mock(pid=81)
        child.poll.return_value = None
        win = {"app_id":session.APP, "pid":81, "id":7, "is_focused":True}
        env = dict(WAYLAND_DISPLAY="wayland-1", OE_PARENT="wayland-0", NIRI_SOCKET="niri.wayland-1.55.sock")
        with patch.dict(os.environ, env), patch.object(session, "query") as query, \
                patch.object(session, "_foreground_bash", return_value=True) as shell, \
                patch.object(session.sp, "run") as send:
            for windows in ([], [win,win], [dict(win,pid=82)], [dict(win,app_id="other")],
                            [dict(win,is_focused=False)], [dict(win,pid=None)]):
                query.return_value = windows
                self.assertFalse(session._request_foot_eof(child))
            query.return_value = [win]
            shell.return_value = False
            self.assertFalse(session._request_foot_eof(child))
            shell.return_value = True
            with patch.dict(os.environ, WAYLAND_DISPLAY="wayland-0"):
                self.assertFalse(session._request_foot_eof(child))
            with patch.dict(os.environ, NIRI_SOCKET="niri.wayland-2.55.sock"):
                self.assertFalse(session._request_foot_eof(child))
            query.side_effect = [[win], [dict(win, id=9)]]
            self.assertFalse(session._request_foot_eof(child))
            query.side_effect = None
            send.assert_not_called()
            self.assertTrue(session._request_foot_eof(child))
            self.assertEqual(send.call_args.args[0], ["wtype", "-M", "ctrl", "-k", "d", "-m", "ctrl"])
            send.side_effect = subprocess.TimeoutExpired([],2)
            self.assertFalse(session._request_foot_eof(child))

    def test_qa_eof_does_not_normalize_foot_failure_or_allow_forced_close(self):
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ, OE_QA_FOOT_EOF="1"):
            for returned, requested, expected in ((0,True,0),(230,True,230),(-15,False,2),(0,False,2)):
                child = Mock(returncode=returned)
                child.poll.return_value = None
                with patch.object(session,"_request_foot_eof",return_value=requested), patch.object(session,"stop"):
                    self.assertEqual(session._finish_clients(Path(d),"full",0,foot=child),expected)
                    self.assertEqual(session._read_duration_done(Path(d)/"duration-done"),expected)

    def test_foreground_shell_must_be_direct_child_on_owned_terminal(self):
        self.assertTrue(session._is_idle_bash("25 (bash) S 81 25 25 312 25 0",81))
        for bad in ("25 (bash) S 12 25 25 312 25", "25 (bash) S 81 25 25 312 26",
                    "25 (bash) S 81 25 25 0 25","25 (sh) S 81 25 25 312 25",
                    "25 (bash) R 81 25 25 312 25", "invalid"):
            self.assertFalse(session._is_idle_bash(bad,81))

    def test_fallback_requires_a_full_driver_session(self):
        for flags in ([], ["--driver", "--check"], ["--driver", "--probe"]):
            with self.subTest(flags=flags), patch.object(sys, "argv", ["niri", "--fallback-software", *flags]), \
                    patch.object(sys, "stderr", io.StringIO()) as err, self.assertRaises(SystemExit) as exc:
                session.main()
            self.assertEqual(2, exc.exception.code)
            self.assertIn("--fallback-software requires --driver", err.getvalue())

    def test_driver_requires_completed_pixels_and_a_real_device(self):
        ok = "probe renderer=bridge\nprobe clear=ok\nprobe texture=32\nprobe exit=ok"
        gpu = "[uml-vk] device=integrated"
        good = subprocess.CompletedProcess([], 0, ok, gpu)
        with patch.object(session.sp, "run", return_value=good) as run:
            session.check_pixels({}, Path(__file__))
            self.assertEqual(run.call_args.kwargs["timeout"], 40)
        for bad in [subprocess.CompletedProcess([], 0, ok, "[uml-vk] device=cpu"),
                    subprocess.CompletedProcess([], 0, ok, gpu + "\n[uml-vk] descriptors=failed"),
                    subprocess.CompletedProcess([], 2, ok, gpu),
                    subprocess.CompletedProcess([], 0, "probe clear=ok", gpu)]:
            with patch.object(session.sp, "run", return_value=bad), self.assertRaises(ValueError):
                session.check_pixels({}, Path(__file__))
        with patch.object(session.sp, "run", side_effect=subprocess.TimeoutExpired([], 40)):
            with self.assertRaises(ValueError):
                session.check_pixels({}, Path(__file__))

    def test_late_gpu_failure_closes_ready_desktop_with_full_startup_buffer(self):
        for cue in (b"wayland=failed", b"presenter=failed", b"descriptors=failed",
                    b"submit=legacy timeline=1 result=-4", b"submit=sync2 timeline=0 result=-4",
                    b"queue seq=53 wait=0 signal=53 same=1 commands=2 result=-4"):
            with self.subTest(cue=cue):
                fault = session.Future()
                trace = b"[uml-vk] " + cue + b"\n[uml-vk] wayland=mixed\n"
                session.monitor(io.BytesIO(trace), ["startup"] * 32, fault=fault)
                process = Mock()
                process.poll.return_value = None
                with self.assertRaisesRegex(ValueError, "Vulkan"):
                    session.wait_for_desktop(process, Mock(), fault, None, threading.Event(), None)
                process.wait.assert_not_called()

    def test_normal_frames_and_unrelated_lines_do_not_end_desktop(self):
        fault = session.Future()
        data = (b"[uml-vk] submit=legacy timeline=1 result=0\n[uml-vk] wayland=mixed\n"
                b"ignored [uml-vk] wayland=failed\n[uml-vk] wayland=failed private\n"
                b"ignored result=-4\n[uml-vk] waiting=semaphore\n")
        session.monitor(io.BytesIO(data), [], fault=fault)
        self.assertFalse(fault.done())
        process, reader = Mock(), Mock()
        process.poll.side_effect = [None, 0]
        process.returncode = 0
        self.assertEqual(0, session.wait_for_desktop(process, reader, fault, None, threading.Event(), None))
        reader.join.assert_called_once_with(timeout=1)

    def test_failed_last_submit_wins_over_clean_process_exit(self):
        fault = session.Future()
        process, reader = Mock(), Mock()
        process.poll.return_value = 0
        reader.join.side_effect = lambda timeout: session.monitor(
            io.BytesIO(b"[uml-vk] submit=legacy timeline=1 result=-4\n"), [], fault=fault)
        with self.assertRaisesRegex(ValueError, "VK_ERROR_DEVICE_LOST"):
            session.wait_for_desktop(process, reader, fault, None, threading.Event(), None)

    @unittest.skipUnless(hasattr(os, "killpg"), "POSIX process groups")
    def test_duration_terminates_compositor_and_propagates_client_rc(self):
        import time
        for ignore_sigterm, client_rc, write_marker in (
            (False, 0, True),
            (True, 0, True),
            (False, 2, True),
            (False, 2, False),
        ):
            with self.subTest(ignore_sigterm=ignore_sigterm, client_rc=client_rc, write_marker=write_marker):
                with tempfile.TemporaryDirectory() as temp:
                    folder = Path(temp)
                    code = (
                        "import signal, time\n"
                        + ("signal.signal(signal.SIGTERM, signal.SIG_IGN)\n" if ignore_sigterm else "")
                        + "print('ready', flush=True)\n"
                        + "time.sleep(30)\n"
                    )
                    proc = subprocess.Popen(
                        [sys.executable, "-c", code],
                        start_new_session=True,
                        stdout=subprocess.PIPE,
                    )
                    try:
                        self.assertEqual(proc.stdout.readline(), b"ready\n")
                        proc.stdout.close()
                        if write_marker:
                            session._write_duration_done(folder, client_rc)
                            t0 = time.monotonic()
                            rc, cleanup_ok = session.wait_for_software_desktop(
                                proc, folder, duration_s=1, grace=0.2,
                            )
                        else:
                            t0 = time.monotonic()
                            rc, cleanup_ok = session.finish_bounded_session(
                                proc, folder, grace=0.2,
                            )
                        elapsed = time.monotonic() - t0
                        self.assertLess(elapsed, 5.0)
                        if ignore_sigterm:
                            self.assertEqual(proc.returncode, -signal.SIGKILL)
                            self.assertNotEqual(rc, 0)
                        else:
                            self.assertEqual(rc, client_rc)
                        self.assertEqual(cleanup_ok, write_marker and client_rc == 0 and not ignore_sigterm)
                        self.assertIsNotNone(proc.poll())
                        self.assertTrue(session._group_gone(proc.pid))
                    finally:
                        if proc.poll() is None:
                            try:
                                os.killpg(proc.pid, signal.SIGKILL)
                            except ProcessLookupError:
                                pass
                            proc.wait(2)

    @unittest.skipUnless(hasattr(os, "killpg"), "POSIX process groups")
    def test_wait_for_desktop_duration_stops_compositor_and_preserves_late_fault(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            proc = subprocess.Popen(
                [sys.executable, "-c", "import time; time.sleep(30)"],
                start_new_session=True,
            )
            reader = Mock()
            fault = session.Future()
            try:
                session._write_duration_done(folder, 0)
                rc = session.wait_for_desktop(
                    proc, reader, fault, None, threading.Event(), None,
                    folder=folder, duration_s=1, grace=0.2,
                )
                self.assertEqual(rc, 0)
                self.assertIsNotNone(proc.poll())
                self.assertTrue(session._group_gone(proc.pid))
                reader.join.assert_called_once_with(timeout=1)
            finally:
                if proc.poll() is None:
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    proc.wait(2)

    def test_submitted_wait_requires_unresponsive_ipc_before_recovery(self):
        waiting = b"[uml-vk] waiting=semaphore\n"
        submit = b"[uml-vk] queue seq=53 wait=0 signal=53 same=1 commands=2 result=0\n"
        gap = b"[uml-vk] timeline target=53 current=51 count=1\n"
        event = threading.Event()
        for trace in [waiting + gap, waiting + submit.replace(b"same=1", b"same=0") + gap,
                      waiting + submit + gap.replace(b"51", b"53")]:
            session.monitor(io.BytesIO(trace), [], event)
            self.assertFalse(event.is_set())
        session.monitor(io.BytesIO(waiting + submit + gap), ["startup"] * 32, event)
        self.assertTrue(event.is_set())
        with tempfile.TemporaryDirectory() as path:
            check = Path(path) / "check-ipc"
            with patch.object(session.time, "monotonic", return_value=100):
                deadline = session.check_stall(check, event, None)
            self.assertEqual(deadline, 112)
            with patch.object(session, "query", side_effect=subprocess.TimeoutExpired([], 4)):
                session.acknowledge(check)
            event.set()
            with patch.object(session.time, "monotonic", return_value=104):
                self.assertEqual(session.check_stall(check, event, deadline), deadline)
            with patch.object(session.time, "monotonic", return_value=112):
                with self.assertRaisesRegex(ValueError, "unresponsive Niri"):
                    session.check_stall(check, event, deadline)
            with patch.object(session, "query", return_value={"winit": {}}):
                session.acknowledge(check)
            self.assertIsNone(session.check_stall(check, event, deadline))
            self.assertFalse(check.exists())

    def test_descriptor_failure_blocks_even_a_ready_session(self):
        trace = "[uml-vk] descriptors=failed"
        self.assertEqual(session.failure_stage(trace), "descriptor update")
        with self.assertRaisesRegex(ValueError, "descriptor"):
            session.driver_status(trace, Path("."), True)

    def test_requires_both_nested_surfaces(self):
        foot = [{"app_id": session.APP}]
        bar = [{"namespace": "dms:bar"}]
        self.assertTrue(session.ready(foot, bar))
        self.assertFalse(session.ready(foot, [{"namespace": "quickshell"}]))
        self.assertFalse(session.ready([{"app_id": "foot"}], bar))
        self.assertFalse(session.ready([], []))
        # Independent layer modes (L3/L4/L6/L7)
        self.assertTrue(session.ready([], [], mode="niri-only"))
        self.assertTrue(session.ready(foot, [], mode="foot-only"))
        self.assertFalse(session.ready([], bar, mode="foot-only"))
        self.assertTrue(session.ready([], bar, mode="dms-only"))
        self.assertFalse(session.ready(foot, [], mode="dms-only"))

    def test_zink_descriptors_allowlist_and_perf2_receipt(self):
        parent = dict(WAYLAND_DISPLAY="wayland-0", ZINK_DESCRIPTORS="lazy")
        stripped = session.configured(parent, None, True)
        self.assertNotIn("ZINK_DESCRIPTORS", stripped)
        self.assertEqual(stripped["ORCHESTELLA_VK_PERF_TRACE"], "1")
        explicit = session.configured(parent, None, True, zink_descriptors="lazy")
        self.assertEqual(explicit["ZINK_DESCRIPTORS"], "lazy")
        with self.assertRaises(ValueError):
            session.configured(parent, None, True, zink_descriptors="invalid")
        perf2 = (
            "[uml-vk] perf2 win_frames=12 win_rpcs=36 win_bytes=8192 cum_rpcs=100 cum_bytes=16384 "
            "direct_sampled=0 direct=0 readback=12 copies=12 qp_n=12 qp_p50=1000 qp_p95=1500 qp_max=2000 "
            "disp_n=0 disp_p50=0 disp_p95=0 disp_max=0 flat=0 same=0 resizes=1"
        )
        self.assertTrue(session.RECEIPT.fullmatch(perf2))
        self.assertFalse(session.RECEIPT.fullmatch(perf2 + " extra"))

    def test_dms_diag_detects_segfault_and_sanitizes(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            fake_home = "/" + "/".join(("home", "alice", "cfg"))
            fake_ip = ".".join(("192", "168", "1", "9"))
            fake_tok = "tok" + "en=" + "synthetic_marker"
            (folder / "client.log").write_text(
                f"INFO go: start {fake_home} {fake_ip}\n"
                "ERROR go: UI exited: signal: segmentation fault\n"
                f"{fake_tok}\n",
                encoding="utf-8",
            )
            buf = io.StringIO()
            old_stdout = sys.stdout
            try:
                sys.stdout = buf
                crashed = session.emit_dms_diag_report(folder, 0)
            finally:
                sys.stdout = old_stdout
            self.assertTrue(crashed)
            out = buf.getvalue()
            self.assertIn("crashed=1", out)
            self.assertNotIn("alice", out)
            self.assertNotIn(fake_ip, out)
            self.assertNotIn("synthetic_marker", out)

    def test_private_wayland_environment(self):
        parent = dict(WAYLAND_DISPLAY="wayland-0", PATH="/usr/bin", WAYLAND_SOCKET="4",
                      GALLIUM_DRIVER="zink", MESA_LOADER_DRIVER_OVERRIDE="zink", VK_ICD_FILENAMES="host",
                      NIRI_SOCKET="old", DISPLAY=":0", XAUTHORITY="old", WAYLAND_DEBUG="1",
                      WINIT_UNIX_BACKEND="x11")
        env = session.configured(parent, None, False)
        self.assertEqual(env["OE_PARENT"], "wayland-0")
        self.assertEqual(env["WINIT_UNIX_BACKEND"], "wayland")
        self.assertEqual(env["QT_QPA_PLATFORM"], "wayland")
        self.assertEqual(env["QT_QUICK_BACKEND"], "software")
        self.assertEqual(env["LIBGL_ALWAYS_SOFTWARE"], "1")
        self.assertEqual(env["GALLIUM_DRIVER"], "llvmpipe")
        self.assertNotIn("MESA_LOADER_DRIVER_OVERRIDE", env)
        self.assertNotIn("VK_ICD_FILENAMES", env)
        self.assertEqual(session.configured(parent, None, True)["GALLIUM_DRIVER"], "zink")
        self.assertNotIn("LIBGL_ALWAYS_SOFTWARE", session.configured(parent, None, True))
        gl = session.configured(parent, None, False, True)
        self.assertNotIn("QT_QUICK_BACKEND", gl)
        self.assertEqual(gl["QSG_RHI_BACKEND"], "opengl")
        self.assertEqual(gl["LIBGL_ALWAYS_SOFTWARE"], "1")
        for key in ("DISPLAY", "XAUTHORITY", "NIRI_SOCKET", "WAYLAND_SOCKET", "WAYLAND_DEBUG"):
            self.assertNotIn(key, env)
            self.assertIn(key, parent)
        self.assertIn("xwayland-satellite { off; }", session.CONFIG)

    def test_optional_private_prefix(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder).resolve()
            env = session.configured({"WAYLAND_DISPLAY": "wayland-0"}, path, False)
            self.assertIn(str(path), env["LD_LIBRARY_PATH"])
            self.assertIn(str(path / "share") + "/dux-qt-runtime/qml", env["QML_IMPORT_PATH"])
            self.assertNotIn("PIPEWIRE_CONFIG_DIR", env)

    def test_only_nested_driver_gets_managed_zink_with_wayland_presentation(self):
        parent = dict(WAYLAND_DISPLAY="wayland-0", VK_DRIVER_FILES="lvp.json",
                      MESA_GLES_VERSION_OVERRIDE="3.2", MESA_GL_VERSION_OVERRIDE="4.5",
                      MESA_LOADER_DRIVER_OVERRIDE="swrast", ORCHESTELLA_QA_WINDOW_FD="7",
                      ORCHESTELLA_VK_HOST_COMPOSITE="1", ORCHESTELLA_VK_TOKEN="stale")
        env = session.configured(parent, None, True)
        self.assertEqual(env["GALLIUM_DRIVER"], "zink")
        self.assertEqual(env["MESA_LOADER_DRIVER_OVERRIDE"], "zink")
        self.assertEqual(env["VK_DRIVER_FILES"], "/etc/orchestella/vulkan/orchestella_icd.json")
        self.assertEqual(env["VK_ICD_FILENAMES"], env["VK_DRIVER_FILES"])
        self.assertEqual(env["ORCHESTELLA_VK_HOST_COMPOSITE"], "0")
        self.assertEqual(parent["ORCHESTELLA_VK_HOST_COMPOSITE"], "1")
        self.assertIn("smithay::backend::renderer::gles=info", env["RUST_LOG"])
        for key in ("MESA_GLES_VERSION_OVERRIDE", "MESA_GL_VERSION_OVERRIDE",
                    "ORCHESTELLA_QA_WINDOW_FD", "ORCHESTELLA_VK_TOKEN"):
            self.assertNotIn(key, env)
        self.assertNotIn("MESA_LOADER_DRIVER_OVERRIDE", session.dms_environment(env))
        fallback = session.configured(env, None, False, True)
        self.assertEqual(fallback["GALLIUM_DRIVER"], "llvmpipe")
        self.assertEqual(fallback["QSG_RHI_BACKEND"], "opengl")
        self.assertNotIn("VK_DRIVER_FILES", fallback)

    def test_dms_validates_the_same_private_config_without_cli_arguments(self):
        with tempfile.TemporaryDirectory() as temp:
            old = Path(temp) / "personal.kdl"
            old.write_text("untouched", encoding="utf-8")
            env = {"NIRI_CONFIG": str(old)}
            cfg = session.prepare_profile(Path(temp), env)
            self.assertEqual(cfg, Path(env["XDG_CONFIG_HOME"]) / "niri" / "config.kdl")
            self.assertEqual(cfg.read_text(encoding="utf-8"), session.CONFIG)
            self.assertTrue((cfg.parent.parent / "dms" / ".firstlaunch").is_file())
            self.assertTrue((cfg.parent.parent / "dms" / ".changelog-2.2").is_file())
            self.assertIn("open-focused false", session.CONFIG)
            self.assertIn("What's New", session.CONFIG)
            self.assertNotIn("NIRI_CONFIG", env)
            with self.assertRaises(FileExistsError):
                session.prepare_profile(Path(temp), env)
            self.assertEqual(old.read_text(encoding="utf-8"), "untouched")

    def test_landscape_profile_fits_two_columns_and_can_change_focus(self):
        with tempfile.TemporaryDirectory() as temp:
            cfg = session.prepare_profile(Path(temp), {}).read_text(encoding="utf-8")
            self.assertIn("default-column-width { proportion 0.5; }", cfg)
            self.assertIn("Mod+Left { focus-column-left; }", cfg)
            self.assertIn("Mod+Right { focus-column-right; }", cfg)
            self.assertIn("Mod+F { maximize-column; }", cfg)
            self.assertIn("Mod+Shift+F { fullscreen-window; }", cfg)

    def test_private_icd_applies_only_to_the_explicit_driver_session(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            library = root / "libvulkan_orchestella.so"
            library.write_bytes(b"local test fixture")
            env = session.configured(dict(WAYLAND_DISPLAY="wayland-0"), None, True)
            session.prepare_profile(root, env, library)
            manifest = Path(env["VK_DRIVER_FILES"])
            self.assertEqual(manifest.parent, root)
            self.assertEqual(env["VK_ICD_FILENAMES"], str(manifest))
            self.assertEqual(json.loads(manifest.read_text())["ICD"]["library_path"], str(library.resolve()))
            self.assertNotIn("VK_DRIVER_FILES", session.dms_environment(env))
            self.assertNotIn("VK_DRIVER_FILES", session.configured(env, None, False, True))

    def test_submission_and_counter_receipts_exclude_arbitrary_strings(self):
        self.assertTrue(session.RECEIPT.fullmatch("[uml-vk] timeline target=18 current=17 count=1"))
        self.assertTrue(session.RECEIPT.fullmatch("[uml-vk] submit=legacy timeline=1 result=-2"))
        self.assertFalse(session.RECEIPT.fullmatch("[uml-vk] submit=legacy timeline=1 result=-2 extra"))
        history = "[uml-vk] queue seq=12 wait=11 signal=12 same=1 commands=1 result=0"
        captured = io.StringIO()
        with patch.object(sys, "stdout", captured):
            session.monitor(io.BytesIO((history + "\n" + history + " private\n").encode()), [])
        self.assertIn(history, captured.getvalue())
        self.assertNotIn("private", captured.getvalue())

    def test_r13_diagnostic_and_perf_receipts_are_allowlisted_and_sanitized(self):
        samples = [
            "[uml-vk] last_ok seq=12 kind=legacy sig=12 cmds=2",
            "[uml-vk] first_fail op=queue_present stage=wayland seq=13 vr=-4",
            "[uml-vk] qdetail seq=12 kind=sync2 tl=1 wait=11 sig=12 same=1 cmds=1 vr=0",
            "[uml-vk] sync seq=13 ok=12 fail_vr=-4 op=queue_present",
            "[uml-vk] wsi img=0 w=800 h=600 acq=0 wl_busy=1 gpu_busy=1 direct=0 readback=5 vr=-4",
            "[uml-vk] perf frames=300 direct=0 readback=300 copies=300 rpcs=600 bytes=1048576 p50=1200 p95=2400 max=4800 flat=1 same=0 resizes=2",
        ]
        for line in samples:
            self.assertTrue(session.RECEIPT.fullmatch(line), line)
            self.assertFalse(session.RECEIPT.fullmatch(line + " extra_private"), line)
        fault = session.Future()
        captured = io.StringIO()
        with patch.object(sys, "stdout", captured):
            session.monitor(io.BytesIO((samples[1] + "\n").encode()), [], fault=fault)
        self.assertEqual(fault.result(), "Vulkan device lost (VK_ERROR_DEVICE_LOST)")
        self.assertIn(samples[1], captured.getvalue())

    @unittest.skipUnless(sys.platform.startswith("linux"), "private glibc search path")
    def test_readback_is_scoped_to_the_selected_niri_binary(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            library = root / "libniri_shm.so"
            library.touch()
            niri = root / "niri"
            niri.touch(mode=0o700)
            env = {"PATH": str(root), "LD_LIBRARY_PATH": "/usr/lib"}
            cmd = session.compositor_command(root, env, library)
            self.assertEqual(cmd[-1], str(niri))
            self.assertEqual(cmd[1], "--library-path")
            self.assertEqual(cmd[2], f"{root}/present:/usr/lib")
            self.assertEqual((root / "present" / "libEGL.so.1").resolve(), library)
            self.assertEqual((root / "present" / "libwayland-egl.so.1").resolve(), library)
            self.assertEqual(env, {"PATH": str(root), "LD_LIBRARY_PATH": "/usr/lib"})
            self.assertEqual(session.compositor_command(root, env, None), ["niri"])
            self.assertTrue(session.RECEIPT.fullmatch("[uml-vk] presenter=readback"))

    def test_zink_virtual_name_alone_cannot_distinguish_lavapipe_beyond_the_bridge(self):
        summary = ("GPU0:\n\tdeviceType         = PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU\n"
                   "\tdeviceName         = Orchestella Virtual Vulkan GPU (Host NDK)\n")
        self.assertEqual(session.physical_gpu(summary), "integrated")
        self.assertEqual(session.physical_gpu(summary.replace("INTEGRATED", "DISCRETE")), "discrete")
        for kind in ("VIRTUAL_GPU", "CPU", "OTHER", ""):
            self.assertIsNone(session.physical_gpu(summary.replace("INTEGRATED_GPU", kind)))
        for bad in ("", summary + summary, summary.replace("Host NDK", "llvmpipe"),
                    summary + "deviceType = PHYSICAL_DEVICE_TYPE_CPU\n"):
            self.assertIsNone(session.physical_gpu(bad))

    def test_driver_checks_live_managed_icd_without_opening_a_wayland_window(self):
        env = session.configured({"WAYLAND_DISPLAY": "wayland-0"}, None, True)
        with patch.object(session.sp, "check_output", return_value=(
                "deviceType = PHYSICAL_DEVICE_TYPE_DISCRETE_GPU\n"
                "deviceName = Orchestella Virtual Vulkan GPU (Host NDK)\n")) as probe:
            self.assertEqual(session.check_driver(env, b"quiet"), "discrete")
            self.assertNotIn("WAYLAND_DISPLAY", probe.call_args.kwargs["env"])
            self.assertEqual(probe.call_args.kwargs["env"]["VK_DRIVER_FILES"], session.ICD)
            self.assertEqual(env["WAYLAND_DISPLAY"], "wayland-0")
            for key in ("ORCHESTELLA_GPU_DISABLED", "DROIDLAYER_GPU_DISABLED",
                        "VIRGL_FORCE_LLVMPIPE", "LIBGL_ALWAYS_SOFTWARE"):
                with self.assertRaises(ValueError):
                    session.check_driver(dict(env, **{key: "1"}), b"")
            with self.assertRaises(ValueError):
                session.check_driver(env, b"quiet orchestella.gpu=0")
            self.assertEqual(probe.call_count, 1)
            probe.return_value = "deviceType = PHYSICAL_DEVICE_TYPE_CPU"
            with self.assertRaises(ValueError):
                session.check_driver(env, b"quiet")
            probe.side_effect = FileNotFoundError("vulkaninfo")
            self.assertIsNone(session.check_driver(env, b"quiet"))

    def test_only_smithay_gles_on_wayland_can_confirm_niri_renderer(self):
        trace = ('DEBUG smithay::backend::winit: Winit backend: Wayland\n'
                 'INFO smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa 25.0.7"\n'
                 'INFO smithay::backend::renderer::gles: GL Renderer: "zink Vulkan 1.1('
                 'Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown))"\n')
        self.assertEqual(session.niri_renderer(trace), "zink")
        self.assertEqual(session.niri_renderer(trace.replace("Wayland", "X11")), "unverified")
        self.assertEqual(session.niri_renderer(trace.replace("ES 3", "ES 2")), "unverified")
        self.assertEqual(session.niri_renderer(trace.replace("smithay", "qt")), "unverified")
        for cpu in ("llvmpipe", "lavapipe", "swrast", "SwiftShader", "softpipe", "CPU", "Software"):
            with self.subTest(cpu=cpu):
                self.assertEqual(session.niri_renderer(trace.replace("Driver Unknown", cpu)), "software")
        self.assertEqual(session.niri_renderer("dms:bar host_composite=active"), "unverified")
        self.assertEqual(session.niri_renderer(trace + trace.replace("zink", "llvmpipe")), "software")

    def test_dms_graphics_are_selected_and_observed_independently(self):
        parent = dict(WAYLAND_DISPLAY="wayland-0", QSG_RHI_BACKEND="vulkan")
        compositor = session.configured(parent, None, True)
        shell = session.dms_environment(compositor)
        self.assertEqual(shell["QT_QUICK_BACKEND"], "software")
        self.assertEqual(shell["GALLIUM_DRIVER"], "llvmpipe")
        self.assertNotIn("VK_DRIVER_FILES", shell)
        self.assertEqual(compositor["GALLIUM_DRIVER"], "zink")
        both = session.dms_environment(session.configured(parent, None, True, True))
        self.assertEqual(both["QSG_RHI_BACKEND"], "opengl")
        self.assertEqual(both["GALLIUM_DRIVER"], "zink")
        self.assertEqual(both["QSG_INFO"], "1")
        gl = ('qt.rhi.general: OpenGL VENDOR: Mesa RENDERER: zink Vulkan 1.1('
              'Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown)) VERSION: OpenGL ES 3.2 Mesa')
        self.assertEqual(session.qt_renderer(gl), "zink")
        self.assertEqual(session.qt_renderer(gl.replace("zink", "llvmpipe")), "software")
        self.assertEqual(session.qt_renderer("QSG_RHI_BACKEND=opengl"), "unverified")
        self.assertEqual(session.niri_renderer(gl), "unverified")

    def test_diagnostics_keep_only_bounded_renderer_evidence_and_isolate_errors(self):
        data = (b"[orchestella-vk-icd] connected hostfs=0 dir='private'\n"
                b"smithay::backend::winit: Winit backend: Wayland\n"
                b"smithay::backend::renderer::gles: GL Version: \"OpenGL ES 3.2 Mesa 25\"\n"
                b"smithay::backend::renderer::gles: GL Renderer: \"llvmpipe (LLVM)\"\n"
                b"MESA: warning: synthetic shader warning\n"
                b"ERROR hostfs=1 dir='secret'\n"
                b"[orchestella-vk-icd] QueuePresent failed vr=-4 wl_active=1 img=0\n")
        evidence = []
        diag_tail = []
        session.monitor(io.BytesIO(data + b"x" * 65536 + b"\n" + data * 100), evidence, diag_tail=diag_tail)
        trace = "\n".join(evidence)
        self.assertNotIn("private", trace)
        self.assertLess(len(trace), 4096)
        self.assertEqual(diag_tail, ["MESA: warning: synthetic shader warning"])
        self.assertEqual(session.niri_renderer(trace), "software")
        self.assertEqual(session.failure_stage(trace), "Vulkan present")
        self.assertEqual(session.failure_stage("libEGL warning: eglInitialize failed"), "EGL initialization")
        self.assertEqual(session.failure_stage(""), "Niri startup")

    def test_emit_failure_diagnostics_prints_redacted_tails(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            (folder / "client.log").write_text(
                "line1\nORCHESTELLA_VK_TOKEN=abc\ntoken=xyz\nfoot: Wayland exit\n",
                encoding="utf-8",
            )
            buf = io.StringIO()
            old_stderr = sys.stderr
            try:
                sys.stderr = buf
                session.emit_failure_diagnostics(folder, ["MESA: warning: depth clip"])
            finally:
                sys.stderr = old_stderr
            out = buf.getvalue()
            self.assertIn("NiriDiag: MESA: warning: depth clip", out)
            self.assertIn("ClientLog: line1", out)
            self.assertIn("ClientLog: foot: Wayland exit", out)
            self.assertNotIn("abc", out)
            self.assertNotIn("xyz", out)

    def test_reject_ready_client_markers_after_renderer_fallback_or_failed_present(self):
        startup = ('smithay::backend::winit: Winit backend: Wayland\n'
                   'smithay::backend::renderer::gles: GL Version: "OpenGL ES 3.2 Mesa"\n'
                   'smithay::backend::renderer::gles: GL Renderer: "zink Vulkan 1.1('
                   'Orchestella Virtual Vulkan GPU (Host NDK) (Driver Unknown))"')
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            self.assertIsNone(session.driver_status(startup, folder, False))
            (folder / "ready").touch()
            self.assertIn("Niri=Zink", session.driver_status(startup, folder, False))
            self.assertIn("DMS=unverified", session.driver_status(startup, folder, True))
            for bad in ("", startup.replace("zink", "llvmpipe"), startup + "\nQueuePresent failed vr=-4"):
                with self.assertRaises(ValueError):
                    session.driver_status(bad, folder, True)

            # A live device receipt can contradict the preflight check. Never
            # let a CPU-backed bridge or a host-only layer count as a commit.
            for kind in ("cpu", "other"):
                with self.assertRaises(ValueError):
                    session.driver_status(startup + "\n[uml-vk] device=" + kind, folder, False)
            trace = startup + "\n[uml-vk] device=integrated\n[uml-vk] wayland=flat"
            self.assertIn("Wayland buffer=flat", session.driver_status(trace, folder, False))
            self.assertIn("Wayland buffer=unverified", session.driver_status(startup, folder, False))
            with self.assertRaises(ValueError):
                session.driver_status(startup, folder, False, require_device=True)
            self.assertIn("Niri=Zink", session.driver_status(trace, folder, False, require_device=True))
            trace += "\n[uml-vk] wayland=mixed"
            self.assertIn("Wayland buffer=mixed", session.driver_status(trace, folder, False))
            # The optional presenter's owned Winit surface takes precedence
            # over the real EGL swap on its private, roleless surface.
            actual = trace + "\n[uml-vk] presenter=readback\n[uml-vk] presenter=flat"
            self.assertIn("Wayland buffer=flat", session.driver_status(actual, folder, False))
            self.assertIn("Wayland buffer=mixed", session.driver_status(
                actual + "\n[uml-vk] presenter=mixed", folder, False))
            with self.assertRaises(ValueError):
                session.driver_status(actual + "\n[uml-vk] presenter=failed", folder, False)
            with self.assertRaises(ValueError):
                session.driver_status(trace + "\n[uml-vk] wayland=failed", folder, True)

    @patch.object(session.time, "sleep")
    @patch.object(session.sp, "check_output")
    def test_slow_first_swap_does_not_kill_the_clients_on_one_ipc_timeout(self, command, sleep):
        command.side_effect = [subprocess.TimeoutExpired("niri", 4),
                               b'[{"app_id":"orchestella-nested"}]', b'[{"namespace":"dms:bar"}]']
        self.assertTrue(session.wait_for_clients(lambda: True))
        self.assertEqual(command.call_count, 3)
        command.reset_mock()
        self.assertFalse(session.wait_for_clients(lambda: False))
        command.assert_not_called()

    @unittest.skipUnless(hasattr(os, "killpg"), "POSIX process groups")
    def test_shutdown_collects_stuck_compositor_even_after_session_leader_exits(self):
        import select
        # Model dbus-run-session exiting while a compositor ignores SIGTERM.
        child = ("import signal,time; signal.signal(signal.SIGTERM,signal.SIG_IGN); "
                 "print('ready',flush=True); time.sleep(10)")
        leader = ("import subprocess,sys; "
                  "subprocess.Popen([sys.executable,'-c',sys.argv[1]])")
        with subprocess.Popen([sys.executable, "-c", leader, child], stdout=subprocess.PIPE,
                              start_new_session=True) as proc:
            try:
                self.assertTrue(select.select([proc.stdout], [], [], 3)[0])
                self.assertEqual(proc.stdout.readline(), b"ready\n")
                proc.wait(3)
                session.stop_session(proc, grace=0.1)
                self.assertTrue(select.select([proc.stdout], [], [], 2)[0])
                self.assertEqual(proc.stdout.read(), b"")
            finally:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass

    def test_read_duration_done_returns_nonzero_on_missing_empty_or_corrupt_marker(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            missing = root / "does-not-exist"
            self.assertEqual(session._read_duration_done(missing), 2)
            self.assertEqual(session._read_duration_done_detail(missing), (2, "duration_marker_unreadable"))

            empty = root / "empty"
            empty.write_text("   \n", encoding="utf-8")
            self.assertEqual(session._read_duration_done(empty), 2)
            self.assertEqual(session._read_duration_done_detail(empty), (2, "duration_marker_invalid"))

            corrupt = root / "corrupt"
            corrupt.write_text("not-an-int\n", encoding="utf-8")
            self.assertEqual(session._read_duration_done(corrupt), 2)
            self.assertEqual(session._read_duration_done_detail(corrupt), (2, "duration_marker_invalid"))

            # Unreadable path (directory) must also return non-zero, never 0.
            subdir = root / "dir_marker"
            subdir.mkdir()
            self.assertEqual(session._read_duration_done(subdir), 2)

            ok = root / "ok"
            ok.write_text("0\n", encoding="utf-8")
            self.assertEqual(session._read_duration_done_detail(ok), (0, "duration_completed"))

            nonzero = root / "nonzero"
            nonzero.write_text("13\n", encoding="utf-8")
            self.assertEqual(session._read_duration_done_detail(nonzero), (13, "duration_client_exit_13"))

    def test_bounded_desktop_never_converts_early_exit_or_bad_marker_into_success(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            marker = folder / "duration-done"
            for bad in (b"\xff", b"0_0\n", b"0\n0\n", b"256\n", b"-0\n"):
                marker.write_bytes(bad)
                self.assertEqual(session._read_duration_done_detail(marker), (2, "duration_marker_invalid"))
            marker.unlink()
            self.assertNotEqual(session._wait_bounded_or_exit(lambda: 0, 15), 0)
            with patch.object(session, "_stop_session_if_real"), patch.object(session, "_group_gone", return_value=True):
                for rc in (0, -11):
                    if rc:
                        session._write_duration_done(folder, 0)
                    proc = Mock(returncode=rc, pid=1001)
                    proc.poll.return_value = rc
                    sw = session.wait_for_software_desktop_detail(proc, folder, duration_s=1)
                    hw = session.wait_for_desktop_detail(proc, Mock(), session.Future(), None,
                                                         threading.Event(), None, folder=folder, duration_s=1)
                    for result in (sw, hw):
                        self.assertNotEqual(result["rc"], 0)
                        self.assertEqual(result["proc_rc"], rc)
                        self.assertFalse(result["cleanup_ok"])

    def test_finish_bounded_session_detail_distinguishes_backstop_leftover_and_client_rc(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            proc = Mock()
            proc.pid = 424242
            proc.poll.return_value = 0

            with patch.object(session, "stop_session"), patch.object(session, "_group_gone", return_value=True):
                d_back = session.finish_bounded_session_detail(proc, folder, backstop=True)
                self.assertEqual(d_back["rc"], 124)
                self.assertEqual(d_back["reason"], "duration_backstop_timeout")
                self.assertFalse(d_back["cleanup_ok"])

                d_miss = session.finish_bounded_session_detail(proc, folder, backstop=False)
                self.assertEqual(d_miss["rc"], 2)
                self.assertEqual(d_miss["reason"], "duration_marker_missing")
                self.assertFalse(d_miss["cleanup_ok"])

            session._write_duration_done(folder, 0)
            with patch.object(session, "stop_session"), patch.object(session, "_group_gone", return_value=False):
                d_left = session.finish_bounded_session_detail(proc, folder, backstop=False)
                self.assertEqual(d_left["rc"], 2)
                self.assertEqual(d_left["reason"], "process_group_leftover")
                self.assertEqual(d_left["client_rc"], 0)
                self.assertFalse(d_left["group_gone"])
                self.assertFalse(d_left["cleanup_ok"])

            with patch.object(session, "stop_session"), patch.object(session, "_group_gone", return_value=True):
                late = session.finish_bounded_session_detail(proc, folder, backstop=True)
                self.assertEqual((late["rc"], late["client_rc"]), (124, 0))
                self.assertFalse(late["cleanup_ok"])

    @patch.object(session.sp, "check_output")
    def test_never_resize_an_ambiguous_window(self, listing):
        listing.return_value = "niri: one\nniri: two\nfoot: niri\n"
        self.assertEqual(len(session.fit_target({}, "wlrctl")), 2)
        listing.side_effect = subprocess.TimeoutExpired("wlrctl", 4)
        self.assertIsNone(session.fit_target({}, "wlrctl"))

    def test_configured_strips_inherited_bash_prompt_env_for_child_only(self):
        base = {
            "WAYLAND_DISPLAY": "wayland-1",
            "PS1": r"\u@\h \w\$ ",
            "PROMPT_COMMAND": "echo bad",
            "BASH_ENV": "/tmp/evil.sh",
            "ENV": "/tmp/shinit",
            "PROMPT_DIRTRIM": "2",
            "HOME": tempfile.gettempdir(),
        }
        result = session.configured(base, None, native=False)
        for key in ("PS1", "PROMPT_COMMAND", "BASH_ENV", "ENV", "PROMPT_DIRTRIM"):
            self.assertNotIn(key, result)
            self.assertIn(key, base)  # caller's dict untouched
        self.assertEqual(result["HOME"], base["HOME"])

    def test_find_close_window_target_requires_unique_confirmed_match(self):
        ok_win = {"id": 42, "app_id": session.APP, "pid": 1234, "is_focused": True}
        self.assertEqual(session.find_close_window_target([ok_win], 1234), (42, "ok"))
        self.assertEqual(session.find_close_window_target([], 1234), (None, "target_missing"))
        self.assertEqual(
            session.find_close_window_target([ok_win, {**ok_win, "id": 43}], 1234),
            (None, "target_ambiguous"),
        )
        self.assertEqual(
            session.find_close_window_target([{**ok_win, "is_focused": False}], 1234),
            (None, "target_unfocused"),
        )
        self.assertEqual(
            session.find_close_window_target([{**ok_win, "is_focused": False}], 1234, require_focus=False),
            (42, "ok"),
        )
        self.assertEqual(
            session.find_close_window_target([{**ok_win, "id": "bad"}], 1234),
            (None, "target_id_invalid"),
        )
        self.assertEqual(
            session.find_close_window_target([{**ok_win, "pid": 9999}], 1234),
            (None, "target_missing"),
        )

    def test_qa_exit_flags_never_inherited_and_failed_quit_is_nonzero(self):
        flags = dict(OE_CLOSE_FOOT_VIA_IPC="1", OE_NIRI_QUIT_ON_EXIT="1", OE_QA_FOOT_EOF="1",
                     OE_PRESENT_GL_FINISH="1", OE_PRESENT_TRACE_REGIONS="1", OE_PRESENT_NATIVE_CONFIG="1",
                     OE_PRESENT_COMPARE_READS="1")
        self.assertFalse(set(flags) & session.configured(
            dict(flags, WAYLAND_DISPLAY="wayland-0"), None, False).keys())
        with tempfile.TemporaryDirectory() as d, patch.dict(os.environ, {"OE_NIRI_QUIT_ON_EXIT": "1"}), \
                patch.object(session, "_request_desktop_quit", return_value=False):
            self.assertEqual(session._finish_clients(Path(d), "full", 0), 2)
            self.assertEqual(session._read_duration_done(Path(d) / "duration-done"), 2)

    def test_quit_waits_for_clients_and_uses_only_nested_group(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "session"
            folder.mkdir()
            env = dict(XDG_RUNTIME_DIR=tmp, OE_PARENT="wayland-0", WAYLAND_DISPLAY="wayland-1",
                       NIRI_SOCKET=str(folder.parent / "niri.wayland-1.555.sock"), OE_NIRI_QUIT_ON_EXIT="1")
            proc = Mock(pid=222, returncode=0)
            proc.poll.return_value = None
            proc.wait.return_value = 0
            with patch.dict(os.environ, env), patch.object(session, "_quit_peer") as run, \
                    patch.object(session.os, "getpgid", return_value=222, create=True) as group, \
                    patch.object(Path, "is_socket", return_value=True), \
                    patch.object(session, "_group_gone", return_value=True), \
                    patch.object(session, "stop_session", return_value=False):
                self.assertEqual(session._finish_clients(folder, "full", 0), 0)
                run.assert_not_called()
                self.assertEqual(session._read_duration_done(folder / "duration-done"), 0)
                def quit_now(sock, owner, group):
                    self.assertEqual((str(sock), owner, group), (env["NIRI_SOCKET"], 555, 222))
                    self.assertEqual(session._read_duration_done(folder / "duration-done"), 0)
                    proc.poll.return_value = 0
                    return True
                run.side_effect = quit_now
                result = session.wait_for_software_desktop_detail(proc, folder, 1, quit_env=env)
                self.assertTrue(result["cleanup_ok"])
                self.assertEqual((result["client_rc"], result["proc_rc"]), (0, 0))
                group.assert_called_with(555)
                run.assert_called_once()
                for message, expected in ((b"", 2), (b"stale INFO niri::input: quitting as requested\n", 2),
                                          (b"2026-01-01T00:00:00Z  \x1b[32mINFO\x1b[0m niri::input: quitting as requested\n", 0)):
                    quit_log = threading.Event()
                    quit_log.set()  # a stale message must be cleared before sending
                    def eof(*args):
                        proc.poll.return_value = 0
                        session.monitor(io.BytesIO(message), [], quit_log=quit_log)
                        return None
                    proc.poll.return_value = None
                    run.side_effect = eof
                    result = session.wait_for_software_desktop_detail(proc, folder, 1, quit_env=env, quit_log=quit_log)
                    self.assertEqual(result["rc"], expected)
                run.reset_mock()
                for failure in ("exited", "group", "ipc", "timeout", "client"):
                    proc.poll.return_value = 0 if failure == "exited" else None
                    group.return_value = 333 if failure == "group" else 222
                    run.side_effect = OSError() if failure == "ipc" else None
                    proc.wait.side_effect = subprocess.TimeoutExpired([], 3) if failure == "timeout" else None
                    if failure == "client":
                        session._write_duration_done(folder, 230)
                    result = session.wait_for_software_desktop_detail(proc, folder, 1, quit_env=env)
                    self.assertFalse(result["cleanup_ok"], failure)
                    self.assertNotEqual(result["rc"], 0)
                    if failure == "client":
                        self.assertEqual(result["client_rc"], 230)
                    self.assertEqual(run.call_count, int(failure in ("ipc", "timeout")))
                    run.reset_mock()

    @unittest.skipUnless(sys.platform.startswith("linux"), "Linux peer credentials")
    def test_private_quit_peer_reads_the_real_reply_and_verifies_owner(self):
        with tempfile.TemporaryDirectory() as tmp, socket.socket(socket.AF_UNIX) as server:
            target = Path(tmp) / "niri.sock"
            server.bind(str(target))
            server.listen(1)
            server.settimeout(3)
            requests = []
            def answer():
                for reply in (None, b'{"Err":"denied"}\n', b'{"Ok":"Handled"}\n'):
                    with server.accept()[0] as conn:
                        conn.settimeout(3)
                        with conn.makefile("rb") as stream:
                            requests.append(stream.readline())
                        if reply:
                            conn.sendall(reply)
            responder = threading.Thread(target=answer)
            responder.start()
            try:
                self.assertFalse(session._quit_peer(target, os.getpid() + 1, os.getpgrp()))
                self.assertFalse(session._quit_peer(target, os.getpid(), os.getpgrp()))
                self.assertTrue(session._quit_peer(target, os.getpid(), os.getpgrp()))
            finally:
                responder.join(4)
            self.assertFalse(responder.is_alive())
            self.assertEqual(requests[0], b"")
            self.assertEqual(json.loads(requests[2]), {"Action": {"Quit": {"skip_confirmation": True}}})

    def test_quad_control_does_not_leak_into_a_normal_desktop(self):
        env = session.configured({"WAYLAND_DISPLAY": "wayland-0", "OE_PRESENT_FLIP_DIAGONAL": "1"}, None, False)
        self.assertNotIn("OE_PRESENT_FLIP_DIAGONAL", env)
        for flags in ([], ["--compare-reads"], ["--mode", "niri-only", "--compare-reads", "--gl-finish"]):
            with patch.object(sys, "argv", ["niri", "--flip-diagonal", *flags]), \
                    patch.object(sys, "stderr", io.StringIO()) as err, self.assertRaises(SystemExit):
                session.main()
            self.assertIn("--flip-diagonal requires", err.getvalue())

    def test_shadow_unroll_is_a_separate_timed_overview_control(self):
        env = session.configured({"WAYLAND_DISPLAY": "wayland-0", "OE_PRESENT_SHADOW_UNROLL": "1"}, None, False)
        self.assertNotIn("OE_PRESENT_SHADOW_UNROLL", env)
        flags = ["--mode", "niri-only", "--compare-reads"]
        for args in ([], ["--compare-reads"], [*flags, "--flip-diagonal"], [*flags, "--native-config"],
                     [*flags, "--gl-finish"], [*flags, "--fallback-software"]):
            with patch.object(sys, "argv", ["niri", "--shadow-unroll", *args]), \
                    patch.object(sys, "stderr", io.StringIO()) as err, self.assertRaises(SystemExit):
                session.main()
            self.assertIn("--shadow-unroll requires", err.getvalue())
        rows = ["[uml-vk] presenter_shadow samples=4 variant=" + v for v in ("base", "debug")]
        with patch("sys.stdout", new_callable=io.StringIO) as output:
            invalid = [rows[0] + " extra", rows[0].replace("4", "3"), rows[1].replace("debug", "other")]
            session.monitor(io.BytesIO("\n".join(invalid + rows).encode()), ["full"] * 48)
        self.assertEqual(output.getvalue().splitlines(), ["Niri " + row for row in rows])

    def test_presenter_reads_survive_full_monitor_only_as_bounded_receipts(self):
        reads = ("[uml-vk] presenter_reads seq=3 blue=8611,0,8611 diff=8611 repeat_diff=0 "
                 "first_blue=976,173 first_diff=976,173")
        empty = ("[uml-vk] presenter_reads seq=64 blue=0,0,0 diff=0 repeat_diff=0 "
                 "first_blue=-1,-1 first_diff=-1,-1")
        unsupported = "[uml-vk] presenter_reads seq=1 unsupported=1908,1401"
        flipped = "[uml-vk] presenter_quad diagonal=flipped"
        valid = [reads, empty, unsupported, flipped]
        invalid = [flipped + " extra", reads + " private", empty.replace("seq=64", "seq=65"),
                   reads.replace("8611", "123456789"), unsupported + " private",
                   unsupported.replace("1908", "fffffffff"), empty.replace("-1", "-2")]
        with patch("sys.stdout", new_callable=io.StringIO) as captured:
            session.monitor(io.BytesIO("\n".join(invalid + valid).encode()), ["full"] * 48)
        self.assertEqual(captured.getvalue().splitlines(), ["Niri " + line for line in valid])

    def test_presenter_diagnostics_survive_monitor_without_arbitrary_text(self):
        messages = [
            "[uml-vk] render_submit seq=3 sem=91 sig=10 cmds=2 dev=3@g2 vr=0",
            "[uml-vk] qdetail seq=3 kind=legacy tl=1 wait=1 sig=10 same=1 cmds=2 dev=3@g2 vr=0",
            "[uml-vk] timeline target=10 current=9 sem=91 dev=3@g2 count=1",
            "[uml-vk] presenter_config rgba=8,8,8,8",
        ]
        with patch("sys.stdout", new_callable=io.StringIO) as captured:
            session.monitor(io.BytesIO("\n".join(messages).encode()), ["full"] * 48)
        self.assertEqual(captured.getvalue().splitlines(), ["Niri " + line for line in messages])
        msg = ("[uml-vk] presenter_diag seq=3 w=1280 h=800 hash=1234567890abcdef "
               "c_2626ff=1 c_132613=0 c_a626a6=0 c_dc5cdc=0 c_dcefdc=0 c_bf40bf=0 "
               "c_36267e=0 c_f5e53e=0 chroma=1 first_xy=320,600")
        with patch("sys.stdout", new_callable=io.StringIO) as captured:
            session.monitor(io.BytesIO((msg + "\n" + msg + " unrelated\n").encode()), [])
        self.assertEqual(captured.getvalue().strip(), "Niri " + msg)

    def test_finish_clients_keeps_foot_230_and_sigkill_as_failures_and_supports_confirmed_close(self):
        with tempfile.TemporaryDirectory() as temp:
            folder = Path(temp)
            # Debian foot SIGTERM exit 230 must NEVER be treated as success.
            foot_230 = Mock(pid=111, returncode=230)
            foot_230.poll.return_value = None
            with patch.object(session, "stop"), patch.dict(os.environ, {}, clear=False):
                os.environ.pop("OE_QA_FOOT_EOF", None)
                os.environ.pop("OE_CLOSE_FOOT_VIA_IPC", None)
                rc = session._finish_clients(folder, "foot-only", 0, foot=foot_230)
                self.assertEqual(rc, 230)

            # SIGKILL (-9) must also fail honestly.
            foot_kill = Mock(pid=112, returncode=-9)
            foot_kill.poll.return_value = None
            with patch.object(session, "stop"):
                rc = session._finish_clients(folder, "foot-only", 0, foot=foot_kill)
                self.assertEqual(rc, -9)

            # Opt-in confirmed close-window succeeds only when IPC confirms target & child exits 0.
            foot_ok = Mock(pid=113, returncode=0)
            foot_ok.poll.return_value = None
            with patch.dict(os.environ, {"OE_CLOSE_FOOT_VIA_IPC": "1"}, clear=False), \
                 patch.object(session, "_request_close_foot_window", return_value=(True, "ok")), \
                 patch.object(session, "stop"):
                rc = session._finish_clients(folder, "foot-only", 0, foot=foot_ok)
                self.assertEqual(rc, 0)

            # Unconfirmed close-window target fails honestly.
            foot_bad = Mock(pid=114, returncode=0)
            foot_bad.poll.return_value = None
            with patch.dict(os.environ, {"OE_CLOSE_FOOT_VIA_IPC": "1"}, clear=False), \
                 patch.object(session, "_request_close_foot_window", return_value=(False, "target_ambiguous")), \
                 patch.object(session, "stop"):
                rc = session._finish_clients(folder, "foot-only", 0, foot=foot_bad)
                self.assertEqual(rc, 2)


if __name__ == "__main__":
    unittest.main()
