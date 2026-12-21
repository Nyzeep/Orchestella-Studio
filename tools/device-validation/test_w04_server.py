"""A successful echo alone cannot stand in for a recovered service."""
import unittest

from run_w04_server import valid_receipt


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
