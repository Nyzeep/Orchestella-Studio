# SPDX-License-Identifier: GPL-3.0-or-later
import unittest
from xml.etree import ElementTree
from pathlib import Path
import audit


class StreamGateTest(unittest.TestCase):
    def test_scoped_signer_pair_has_no_general_storage_or_network_permissions(self):
        here = Path(__file__).resolve().parent
        ns = "{http://schemas.android.com/apk/res/android}"
        store = ElementTree.parse(here / "Provider.xml").getroot()
        client = ElementTree.parse(here / "Client.xml").getroot()
        self.assertNotEqual(store.get("package"), client.get("package"))
        for root in (store, client):
            self.assertEqual(root.find("uses-sdk").get(ns + "targetSdkVersion"), "36")
            self.assertIsNone(root.get(ns + "sharedUserId"))
            self.assertEqual(root.find("application").get(ns + "allowBackup"), "false")
            self.assertEqual(root.find("application").get(ns + "testOnly"), "true")
            self.assertIsNone(root.find("application/activity"))
            self.assertEqual(root.find("instrumentation").get(ns + "targetPackage"), root.get("package"))
        self.assertEqual(list(client.find("application")), [])
        self.assertEqual(store.findall("uses-permission"), [])
        rule = store.find("permission")
        self.assertEqual(rule.get(ns + "protectionLevel"), "signature")
        issue, provider = store.findall("application/provider")
        self.assertEqual(issue.get(ns + "permission"), rule.get(ns + "name"))
        self.assertEqual([p.get(ns + "name") for p in client.findall("uses-permission")], [rule.get(ns + "name")])
        self.assertEqual(provider.get(ns + "permission"), "android.permission.MANAGE_DOCUMENTS")
        self.assertEqual(provider.get(ns + "grantUriPermissions"), "true")

    def test_fault_requires_exact_prefix_and_explicit_reason(self):
        record = dict(mode="space", size=4 * audit.MIB, length=audit.MIB, writeBytes=audit.MIB,
                      readBytes=-1, receipt="保存空间不足", injected="ENOSPC", ok=True, originalIntact=True,
                      released=True, availableBefore=4 * 1024**3, availableAfter=3 * 1024**3,
                      clientStartKiB=1, clientPeakKiB=2, providerPeakKiB=2, providerStartKiB=1)
        self.assertEqual(audit.review(record)["length"], audit.MIB)
        for key, value in (("ok", False), ("released", False), ("originalIntact", False), ("injected", ""),
                           ("length", 0), ("writeBytes", 11), ("readBytes", 1), ("providerPeakKiB", 0)):
            with self.assertRaises(ValueError):
                audit.review({**record, key: value})

    def test_reopen_does_not_trust_matching_application_digests(self):
        n = 4 * audit.MIB
        digest = audit.expected(n)
        record = dict(mode="retry", size=n, length=n, writeBytes=n, readBytes=n, reopenBytes=n,
                      writeSamples=3, readSamples=3, writeNs=100, readNs=100, reopenNs=100, renamed=True,
                      expected=digest, observed=digest, injected="", receipt="已保存并核验", ok=True,
                      originalIntact=True, released=True, availableBefore=4 * 1024**3,
                      availableAfter=3 * 1024**3, clientStartKiB=1, clientPeakKiB=2,
                      providerPeakKiB=2, providerStartKiB=1)
        self.assertEqual(audit.review(record)["sha256"], digest)
        for delta in (dict(expected="0" * 64, observed="0" * 64), dict(readSamples=0),
                      dict(reopenBytes=n-1), dict(writeNs=0), dict(renamed=False)):
            with self.assertRaises(ValueError):
                audit.review({**record, **delta})


if __name__ == "__main__":
    unittest.main()
