"""A successful echo alone cannot stand in for a recovered service."""
import json
import subprocess
import unittest
import uuid
from unittest.mock import Mock, patch

from run_w04_server import checkpoint, main, reboot_waiting, valid_receipt, wait_for_result


class ServiceReceiptTest(unittest.TestCase):
    def setUp(self):
        self.service = dict(guest_http=True, initial_http=True, new_kernel=True, same_container=True,
                            cleanup_pending=False,
                            container_listed=True, container_stopped=True, container_started=True,
                            same_backend=True, same_volume=True, recovered_http=True, cleaned=True,
                            background_target_s=15, background_checks=6, background_ms=15100,
                            max_gap_ms=2600, noninteractive_checks=0, network_changes=0,
                            first_listener_closed=True, lan_http=True,
                            lan_stayed_closed=True)
        self.phases = dict(service=self.service, first_stop=dict(stopped=True, forced=False),
                           stop=dict(stopped=True, forced=False))

    def test_reboot_needs_independent_positive_evidence(self):
        self.assertTrue(valid_receipt(self.phases, True, True, False))
        for key in self.service:
            with self.subTest(key=key):
                service = dict(self.service)
                del service[key]
                self.assertFalse(valid_receipt(dict(self.phases, service=service), True, True, False))
        self.service["background_ms"] = 14999
        self.assertFalse(valid_receipt(self.phases, True, False, False))

    def test_both_stops_must_be_graceful(self):
        for step in ("first_stop", "stop"):
            for bad in ({"stopped": True}, {"stopped": True, "forced": True},
                        {"stopped": False, "forced": False}):
                self.assertFalse(valid_receipt({**self.phases, step: bad}, True, False, False))

    def test_long_run_cannot_reuse_a_short_receipt_or_hide_a_pause(self):
        def valid():
            return valid_receipt(self.phases, True, False, False, background_seconds=600)

        self.assertFalse(valid())
        self.service.update(background_target_s=600, background_checks=20, background_ms=600120,
                            max_gap_ms=30080, noninteractive_checks=8, network_changes=1,
                            first_listener_closed=True)
        self.assertTrue(valid())
        for key, bad in (("background_target_s", 15), ("background_checks", 19),
                         ("background_ms", 599999), ("max_gap_ms", 80000),
                         ("noninteractive_checks", 21), ("network_changes", -1),
                         ("first_listener_closed", False)):
            with self.subTest(key=key):
                previous = self.service[key]
                self.service[key] = bad
                self.assertFalse(valid())
                self.service[key] = previous

    def test_lan_is_optional_but_must_be_revoked_if_requested(self):
        self.service.pop("lan_stayed_closed")
        self.service.pop("lan_http")
        self.assertTrue(valid_receipt(self.phases, True, False, False))
        self.assertFalse(valid_receipt(self.phases, True, True, False))

    def test_ordinary_and_reboot_receipts_are_not_interchangeable(self):
        echo = dict(forwarding=dict(tcp_round_trip=True, udp_round_trip=True, same_host_port=True,
                                    listeners_revoked=True, lan_tcp_udp=True),
                    docker=dict(container_port=True), stop=self.phases["stop"])
        self.assertTrue(valid_receipt(echo, False, True, False))
        self.assertFalse(valid_receipt(echo, True, True, False))
        self.assertFalse(valid_receipt(self.phases, False, True, False))

    def test_eight_hours_and_twelve_hours_require_sparse_supervised_samples(self):
        for seconds, count in ((3601, 13), (28800, 96), (43200, 144)):
            interval = (seconds * 1000 + count - 1) // count
            self.service.update(background_target_s=seconds, background_checks=count, background_planned=count,
                                background_ms=seconds * 1000 + 90, interval_ms=interval,
                                max_gap_ms=interval + 100, supervised=True,
                                foreground_service_checks=count, wake_lock_checks=count - 1)
            self.assertTrue(valid_receipt(self.phases, True, False, False, seconds))
            for key, bad in (("foreground_service_checks", count - 1), ("max_gap_ms", interval + 10001),
                             ("background_checks", count * 10), ("wake_lock_checks", True),
                             ("supervised", False), ("background_planned", count - 1),
                             ("interval_ms", 30000), ("background_ms", seconds * 1000 + 10001)):
                with self.subTest(seconds=seconds, key=key):
                    receipt = dict(self.phases, service={**self.service, key: bad})
                    self.assertFalse(valid_receipt(receipt, True, False, False, seconds))
        self.assertFalse(valid_receipt(self.phases, True, False, False, 43201))

    def screen_off_phases(self, seconds=3660, count=13):
        interval = (seconds * 1000 + count - 1) // count
        service = dict(self.service, background_target_s=seconds, background_checks=count,
                       background_planned=count, interval_ms=interval, max_gap_ms=interval + 100,
                       background_ms=seconds * 1000 + 90, supervised=True, noninteractive_checks=count,
                       foreground_service_checks=count, wake_lock_checks=count)
        return dict(self.phases, service=service, boot={"ready_ms": 1500}, second_boot={"ready_ms": 1800})

    def test_screen_off_requires_every_sample_and_both_boot_receipts(self):
        for seconds, count in ((15, 6), (3660, 13), (28800, 96), (43200, 144)):
            phases = self.screen_off_phases(seconds, count)

            def valid(receipt):
                return valid_receipt(receipt, True, False, False, seconds, require_screen_off=True)

            with self.subTest(seconds=seconds):
                self.assertTrue(valid(phases))
                for key in ("noninteractive_checks", "foreground_service_checks", "wake_lock_checks"):
                    for bad in (count - 1, count + 1, True, None, float(count)):
                        self.assertFalse(valid(dict(phases, service={**phases["service"], key: bad})), key)
                for key in ("supervised", "same_container", "same_backend", "same_volume",
                            "new_kernel", "recovered_http", "cleaned", "first_listener_closed"):
                    self.assertFalse(valid(dict(phases, service={**phases["service"], key: False})), key)
                self.assertFalse(valid(dict(phases, service={**phases["service"], "cleanup_pending": True})))
                for key in ("boot", "second_boot"):
                    for bad in (None, [], {}, {"ready_ms": True}, {"ready_ms": 0}, {"ready_ms": "100"}):
                        self.assertFalse(valid({**phases, key: bad}), key)
                for key in ("first_stop", "stop"):
                    self.assertFalse(valid({**phases, key: {"stopped": True, "forced": True}}))

    def test_screen_off_wake_only_after_complete_background_samples(self):
        phases = self.screen_off_phases()
        del phases["second_boot"], phases["stop"]
        for key in ("cleaned", "same_container", "same_backend", "same_volume", "recovered_http", "new_kernel"):
            del phases["service"][key]
        phases["service"]["cleanup_pending"] = True
        result = dict(status="incomplete", stage="second_boot", phases=phases)
        self.assertTrue(reboot_waiting(result, 3660, require_screen_off=True))
        for change in (dict(second_boot={"ready_ms": 1}), dict(stop=self.phases["stop"]),
                       dict(service={**phases["service"], "cleanup_pending": False})):
            self.assertFalse(reboot_waiting(dict(result, phases={**phases, **change}), 3660, require_screen_off=True))
        phases["service"]["noninteractive_checks"] -= 1
        self.assertTrue(reboot_waiting(result, 3660))
        self.assertFalse(reboot_waiting(result, 3660, require_screen_off=True))

    @patch("run_w04_server.owner")
    def test_wait_blocks_between_renewals_and_stops_on_receipt(self, renew):
        process = Mock()
        process.communicate.side_effect = [subprocess.TimeoutExpired("test", 90), ("result", "")]
        self.assertEqual("result", wait_for_result(process, ["fake"], "run", 28800, True))
        renew.assert_called_once_with(["fake"], "run", "refresh")
        self.assertEqual(90, process.communicate.call_args_list[0].kwargs["timeout"])

    @patch("run_w04_server.time.monotonic", side_effect=[0, 0, 18, 18, 29, 29])
    @patch("run_w04_server.owner")
    @patch("run_w04_server.checkpoint")
    @patch("run_w04_server.subprocess.run")
    def test_optional_display_wake_occurs_once_after_verified_shutdown(self, run, read, renew, clock):
        process = Mock()
        process.poll.return_value = None
        process.communicate.side_effect = [subprocess.TimeoutExpired("test", 15),
                                           subprocess.TimeoutExpired("test", 90), ("done", "")]
        read.return_value = dict(status="incomplete", stage="second_boot", phases=self.phases)
        self.assertEqual("done", wait_for_result(process, ["fake"], "run", 15, True, wake_instance="guest"))
        read.assert_called_once_with(["fake"], "guest", "run")
        run.assert_called_once_with(["fake", "shell", "input", "keyevent", "KEYCODE_WAKEUP"],
                                    check=True, capture_output=True, timeout=10)
        self.assertEqual(2, renew.call_count)

    def test_no_wake_for_partial_or_unrelated_observations(self):
        candidate = dict(status="incomplete", stage="second_boot", phases=self.phases)
        self.assertTrue(reboot_waiting(candidate, 15))
        for change in (dict(stage="service_background"), dict(stage="service_cleanup"), dict(status="ok"),
                       dict(phases=[]), dict(phases={}), dict(phases={**self.phases, "first_stop": {"forced": True}}),
                       dict(phases={**self.phases, "service": {**self.service, "first_listener_closed": False}}),
                       dict(phases={**self.phases, "service": {**self.service, "background_checks": 5}})):
            self.assertFalse(reboot_waiting({**candidate, **change}, 15))
        self.assertFalse(reboot_waiting(candidate, 28800))
        self.assertFalse(reboot_waiting({}, 15))

    @patch("run_w04_server.subprocess.Popen")
    def test_display_options_require_reboot_test(self, start):
        for flag in ("--wake-for-reboot", "--require-screen-off"):
            with patch("sys.argv", ["probe", "--instance-id", str(uuid.uuid4()), flag]), \
                    patch("sys.stderr"), self.assertRaises(SystemExit):
                main()
        start.assert_not_called()

    @patch("builtins.print")
    @patch("run_w04_server.owner")
    @patch("run_w04_server.subprocess.Popen")
    def test_screen_off_cli_grades_the_actual_receipt_even_if_probe_reports_ok(self, launch, lease, output):
        instance = str(uuid.uuid4())
        token = uuid.uuid4()
        process = launch.return_value.__enter__.return_value
        process.returncode = 0
        phases = self.screen_off_phases()
        payload = dict(phase="server", instance_id=instance, run_token=token.hex, status="ok", phases=phases)
        argv = ["probe", "--instance-id", instance, "--service-reboot", "--background-seconds", "3660",
                "--require-screen-off"]
        for checks, expected in ((13, 0), (12, 1)):
            phases["service"]["wake_lock_checks"] = checks
            process.communicate.return_value = ("INSTRUMENTATION_RESULT: w04_desktop_result=" + json.dumps(payload)
                                                + "\nINSTRUMENTATION_CODE: -1\n", "")
            with patch("sys.argv", argv), patch("run_w04_server.uuid.uuid4", return_value=token):
                self.assertEqual(expected, main())
            command = launch.call_args.args[0]
            self.assertEqual("true", command[command.index("require_screen_off") + 1])
            report = json.loads(output.call_args.args[0])
            self.assertEqual(expected == 0, report["passed"])
            self.assertTrue(report["require_screen_off"])
            if expected:
                self.assertTrue(report["error"])
            self.assertEqual("cancel", lease.call_args.args[-1])

    @patch("builtins.print")
    @patch("run_w04_server.checkpoint", return_value={})
    @patch("run_w04_server.owner")
    @patch("run_w04_server.subprocess.Popen")
    def test_success_payload_does_not_override_instrumentation_failure(self, launch, lease, read, output):
        instance, token = str(uuid.uuid4()), uuid.uuid4()
        process = launch.return_value.__enter__.return_value
        phases = self.screen_off_phases(seconds=60, count=6)
        payload = dict(phase="server", instance_id=instance, run_token=token.hex, status="ok", phases=phases)
        result = "INSTRUMENTATION_RESULT: w04_desktop_result=" + json.dumps(payload) + "\r\n"
        finish = "INSTRUMENTATION_CODE: -1\r\n"
        argv = ["probe", "--instance-id", instance, "--service-reboot", "--background-seconds", "60",
                "--require-screen-off"]
        for label, raw, adb_rc, accepted in (
                ("ok", result + finish, 0, True),
                ("truncated", result, 0, False),
                ("cancelled", result + "INSTRUMENTATION_CODE: 0\n", 0, False),
                ("crash", result + "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n" + finish, 0, False),
                ("failure", result + "INSTRUMENTATION_FAILED: aborted\n" + finish, 0, False),
                ("duplicate", result + result + finish, 0, False),
                ("conflicting", result + "INSTRUMENTATION_CODE: 0\n" + finish, 0, False),
                ("out_of_order", finish + result, 0, False),
                ("adb_error", result + finish, 1, False)):
            with self.subTest(label=label), patch("sys.argv", argv), \
                    patch("run_w04_server.uuid.uuid4", return_value=token):
                process.returncode = adb_rc
                process.communicate.return_value = (raw, "")
                self.assertEqual(0 if accepted else 1, main())
                report = json.loads(output.call_args.args[0])
                self.assertIs(accepted, report["passed"])
                self.assertNotIn(token.hex, output.call_args.args[0])
                if not accepted:
                    self.assertTrue(report["error"])

    @patch("run_w04_server.subprocess.check_output")
    def test_mismatched_checkpoints_are_never_reported_as_current(self, read):
        read.return_value = json.dumps(dict(phase="server", instance_id="test", run_token="current",
                                            stage="service_background", status="incomplete", phases=self.phases))
        self.assertEqual({}, checkpoint(["fake"], "test", "old"))
        self.assertEqual({}, checkpoint(["fake"], "other"))
        latest = checkpoint(["fake"], "test", "current")
        self.assertEqual("incomplete", latest["status"])
        self.assertNotIn("passed", latest)
        self.assertNotIn("run_token", latest)
        self.assertNotIn("instance_id", latest)

    @patch("builtins.print")
    @patch("run_w04_server.subprocess.check_output")
    @patch("run_w04_server.owner")
    @patch("run_w04_server.subprocess.Popen")
    def test_stale_final_error_cannot_expose_other_run_or_reuse_an_old_pass(self, launch, lease, read, output):
        instance = str(uuid.uuid4())
        token = uuid.uuid4()
        old = dict(phase="server", instance_id=instance, run_token=uuid.uuid4().hex, status="ok",
                   phases=self.screen_off_phases())
        read.return_value = json.dumps(old)
        process = launch.return_value.__enter__.return_value
        process.returncode = 0
        for stale in (old, dict(old, status="error", run_token=token.hex, instance_id=str(uuid.uuid4()))):
            process.communicate.return_value = ("INSTRUMENTATION_RESULT: w04_desktop_result=" + json.dumps(stale)
                                                + "\nINSTRUMENTATION_CODE: -1\n", "")
            with patch("sys.argv", ["probe", "--instance-id", instance, "--service-reboot",
                                    "--background-seconds", "3660", "--require-screen-off"]), \
                    patch("run_w04_server.uuid.uuid4", return_value=token):
                self.assertEqual(1, main())
            report = json.loads(output.call_args.args[0])
            self.assertFalse(report["passed"])
            self.assertNotIn("phases", report)
            self.assertEqual({}, report["last"])
            self.assertEqual((token.hex, "cancel"), lease.call_args.args[1:])

    def test_ssh_does_not_accept_unit_state_or_listening_alone(self):
        ssh = dict(relay_ready=True, loopback_bound=True, openssh_banner=True, revoked=True)
        phases = dict(local_ssh=ssh, stop=self.phases["stop"])
        self.assertTrue(valid_receipt(phases, False, False, False, check_ssh=True))
        self.assertFalse(valid_receipt(phases, False, True, False, check_ssh=True))
        for k in ssh:
            partial = dict(phases, local_ssh={**ssh, k: False, "ssh_unit_active": True})
            self.assertFalse(valid_receipt(partial, False, False, False, check_ssh=True))

    @patch("builtins.print")
    @patch("run_w04_server.checkpoint")
    @patch("run_w04_server.owner")
    @patch("run_w04_server.subprocess.Popen")
    def test_interrupt_requests_cleanup_before_waiting_and_reports_failure(self, launch, lease, read, output):
        process = launch.return_value.__enter__.return_value
        read.return_value = dict(status="incomplete", stage="service_deploy",
                                 phases={"service": {"cleanup_pending": True}})
        actions = []
        lease.side_effect = lambda adb, token, action: actions.append(action)

        def communicate(timeout):
            if timeout == 90:
                raise KeyboardInterrupt()
            self.assertEqual("cancel", actions[-1])
            self.assertEqual(180, timeout)
            return "", ""

        process.communicate.side_effect = communicate
        with patch("sys.argv", ["probe", "--instance-id", str(uuid.uuid4()),
                                "--service-reboot", "--background-seconds", "28800", "--require-screen-off"]):
            self.assertEqual(130, main())
        self.assertEqual("create", actions[0])
        process.kill.assert_not_called()
        read.assert_called_once()
        receipt = json.loads(output.call_args.args[0])
        self.assertFalse(receipt["passed"])
        self.assertTrue(receipt["require_screen_off"])
        self.assertTrue(receipt["last"]["phases"]["service"]["cleanup_pending"])
        self.assertEqual("incomplete", receipt["last"]["status"])

    def test_malformed_result_fails_closed(self):
        for bad in (None, [], {"stop": None}, dict(self.phases, service=None)):
            self.assertFalse(valid_receipt(bad, True, False, False))

    def test_resolve_adb_refuses_legacy_windows_stub(self):
        import run_w04_server
        legacy_adb = "\\".join(("C:", "WINDOWS", "adb.exe"))
        sdk_adb = "\\".join(("C:", "Sdk", "platform-tools", "adb.exe"))
        with patch.object(run_w04_server.os, "name", "nt"), patch.dict(run_w04_server.os.environ, {}, clear=True):
            with self.assertRaisesRegex(RuntimeError, "Legacy Windows adb.exe"):
                run_w04_server.resolve_adb(legacy_adb)
            self.assertEqual(
                sdk_adb,
                run_w04_server.resolve_adb(sdk_adb),
            )
