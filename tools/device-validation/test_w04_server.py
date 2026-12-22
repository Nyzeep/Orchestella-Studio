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
    def test_display_wake_requires_reboot_test(self, start):
        with patch("sys.argv", ["probe", "--instance-id", str(uuid.uuid4()), "--wake-for-reboot"]), \
                patch("sys.stderr"), self.assertRaises(SystemExit):
            main()
        start.assert_not_called()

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

    def test_ssh_does_not_accept_unit_state_or_listening_alone(self):
        ssh = dict(relay_ready=True, loopback_bound=True, openssh_banner=True, revoked=True)
        phases = dict(local_ssh=ssh, stop=self.phases["stop"])
        self.assertTrue(valid_receipt(phases, False, False, False, check_ssh=True))
        self.assertFalse(valid_receipt(phases, False, True, False, check_ssh=True))
        for k in ssh:
            partial = dict(phases, local_ssh={**ssh, k: False, "ssh_unit_active": True})
            self.assertFalse(valid_receipt(partial, False, False, False, check_ssh=True))

    @patch("builtins.print")
    @patch("run_w04_server.checkpoint", return_value={"status": "incomplete"})
    @patch("run_w04_server.owner")
    @patch("run_w04_server.subprocess.Popen")
    def test_interrupt_requests_cleanup_before_waiting_and_reports_failure(self, launch, lease, read, output):
        process = launch.return_value.__enter__.return_value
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
                                "--service-reboot", "--background-seconds", "28800"]):
            self.assertEqual(130, main())
        self.assertEqual("create", actions[0])
        process.kill.assert_not_called()
        read.assert_called_once()
        receipt = json.loads(output.call_args.args[0])
        self.assertFalse(receipt["passed"])
        self.assertEqual("incomplete", receipt["last"]["status"])

    def test_malformed_result_fails_closed(self):
        for bad in (None, [], {"stop": None}, dict(self.phases, service=None)):
            self.assertFalse(valid_receipt(bad, True, False, False))
