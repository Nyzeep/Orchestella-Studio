import io
import unittest

from check_w04_instrumentation import check_manifest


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


if __name__ == "__main__":
    unittest.main()
