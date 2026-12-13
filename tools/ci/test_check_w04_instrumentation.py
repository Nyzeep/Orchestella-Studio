import io
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from check_w04_instrumentation import APP_PACKAGE, PROBE_NAMES, QA_PACKAGE, check_manifest, check_pair


def manifest(*entries, package="io.github.nyzeep.orchestella.qa.w04.test",
             target="io.github.nyzeep.orchestella.qa.w04"):
    instrumentations = "".join(
        f'<instrumentation android:name="io.github.nyzeep.orchestella.{name}" '
        f'android:targetPackage="{target}" />' for name in entries
    )
    return io.StringIO(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        f'package="{package}">{instrumentations}</manifest>'
    )


class W04InstrumentationTest(unittest.TestCase):
    def test_three_distinct_probes(self):
        check_manifest(manifest("W04DesktopAcceptanceProbe",
                                "W04GpuBlenderAcceptanceProbe",
                                "W04ShmAbBenchmarkProbe"))

    def test_historical_duplicate_does_not_mask_missing_probe(self):
        with self.assertRaisesRegex(ValueError, "missing.*DesktopAcceptanceProbe.*unexpected.*ShmAbBenchmarkProbe"):
            check_manifest(manifest("W04ShmAbBenchmarkProbe",
                                    "W04GpuBlenderAcceptanceProbe",
                                    "W04ShmAbBenchmarkProbe"))

    def test_all_probes_must_target_the_isolated_package(self):
        with self.assertRaisesRegex(ValueError, "instrumentation mismatch"):
            check_manifest(manifest("W04DesktopAcceptanceProbe",
                                    "W04GpuBlenderAcceptanceProbe",
                                    "W04ShmAbBenchmarkProbe",
                                    target="io.github.nyzeep.orchestella"))

    def test_manifest_must_come_from_the_isolated_test_apk(self):
        with self.assertRaisesRegex(ValueError, "expected package"):
            check_manifest(manifest(package="io.github.nyzeep.orchestella"))

    def test_standard_app_has_no_registrations(self):
        check_manifest(manifest(package=APP_PACKAGE), "standard-app")

    def test_qa_target_app_has_no_registrations(self):
        check_manifest(manifest(package=QA_PACKAGE), "qa-app")

    def test_standard_rejects_even_one_runner(self):
        with self.assertRaisesRegex(ValueError, "unexpected instrumentation"):
            check_manifest(manifest("W04DesktopAcceptanceProbe", package=APP_PACKAGE), "standard-app")

    def test_qa_app_rejects_test_apk_and_registered_probe(self):
        with self.assertRaisesRegex(ValueError, "expected package"):
            check_manifest(manifest(), "qa-app")
        with self.assertRaisesRegex(ValueError, "unexpected instrumentation"):
            check_manifest(manifest("W04ShmAbBenchmarkProbe", package=QA_PACKAGE), "qa-app")

    def test_main_apks_not_interchangeable(self):
        with self.assertRaisesRegex(ValueError, "expected package"):
            check_manifest(manifest(package=QA_PACKAGE), "standard-app")
        with self.assertRaisesRegex(ValueError, "expected package"):
            check_manifest(manifest(package=APP_PACKAGE), "qa-app")

    def test_missing_or_extra_registration_fails(self):
        with self.assertRaisesRegex(ValueError, "instrumentation mismatch"):
            check_manifest(manifest(*PROBE_NAMES[:-1]))
        with self.assertRaisesRegex(ValueError, "instrumentation mismatch"):
            check_manifest(manifest(*PROBE_NAMES, PROBE_NAMES[-1]))

    def pair(self, version="1.2.3", test_version=None, sha=None):
        sha = "1" * 64 if sha is None else sha
        test_version = "1.2.3-apk." + "1" * 64 if test_version is None else test_version
        def versioned(doc, value):
            return io.StringIO(doc.getvalue().replace("<manifest ", f'<manifest android:versionName="{value}" ', 1))
        return (versioned(manifest(package=QA_PACKAGE), version),
                versioned(manifest(*PROBE_NAMES), test_version), sha)

    def test_pair_matches_actual_qa_app_version_and_digest(self):
        check_pair(*self.pair())

    def test_pair_does_not_mix_versions_or_hashes(self):
        for values in ({"version":"1.2.2"}, {"test_version":"1.2.3"}, {"sha":"2"*64}):
            with self.subTest(values=values), self.assertRaisesRegex(ValueError, "version binding"):
                check_pair(*self.pair(**values))

    def test_pair_rejects_absent_version_and_noncanonical_digest(self):
        for values in ({"version":""}, {"sha":"bad"}, {"sha":"A"*64}):
            with self.subTest(values=values), self.assertRaises(ValueError):
                check_pair(*self.pair(**values))

    def test_public_failure_is_counts_and_fixed_tokens_only(self):
        import subprocess
        import sys
        from pathlib import Path
        probe = Path(__file__).with_name("check_w04_instrumentation.py")
        data = manifest("SyntheticUnlistedRunner").getvalue()
        p = subprocess.run([sys.executable, "-B", str(probe), "--public-errors"],
                           input=data, text=True, capture_output=True)
        self.assertEqual(p.returncode, 1)
        self.assertEqual(p.stderr.strip(), "W04_INSTRUMENTATION_FAIL kind=qa-test code=PROBE_SET_MISMATCH missing=3 unexpected=1")
        self.assertNotIn("SyntheticUnlistedRunner", p.stdout + p.stderr)


if __name__ == "__main__":
    unittest.main()
