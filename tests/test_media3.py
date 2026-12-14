# SPDX-License-Identifier: AGPL-3.0-only
import unittest

from scripts.release.check_media3 import SUITES, verify


def report(suites=SUITES, code=0, total=len(SUITES)):
    return "".join(
        f"INSTRUMENTATION_STATUS: class={suite}\n"
        f"INSTRUMENTATION_STATUS: numtests={total}\n"
        "INSTRUMENTATION_STATUS: test=play\n"
        f"INSTRUMENTATION_STATUS_CODE: {code}\n"
        for suite in suites
    ) + "INSTRUMENTATION_CODE: -1\n"


class Media3Tests(unittest.TestCase):
    def test_all_three_suites_must_complete(self):
        self.assertEqual(dict.fromkeys(SUITES, 1), verify(report()))
        with self.assertRaises(ValueError):
            verify(report(SUITES[:1], total=1))

    def test_skipped_failed_truncated_and_incomplete_runs_are_rejected(self):
        for output in (report(code=-3), report(code=-2), report(total=4),
                       report().split("INSTRUMENTATION_CODE:")[0], ""):
            with self.subTest(output=output), self.assertRaises(ValueError):
                verify(output)
