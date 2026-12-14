# SPDX-License-Identifier: AGPL-3.0-only
"""Run the release acceptance suites on the isolated Android test app."""
from collections import Counter
import os
import subprocess


SUITES = (
    "app.caimack.playback.QueuePlaybackDeviceTest",
    "app.caimack.playback.CarMediaSessionDeviceTest",
    "app.caimack.playback.StreamResilienceDeviceTest",
)
RUNNER = "app.caimack.uitest.test/androidx.test.runner.AndroidJUnitRunner"


def verify(output):
    # adb can exit successfully even if the instrumentation failed or ran a subset.
    status = {}
    passed = set()
    total = None
    for line in output.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            status[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = line.removeprefix("INSTRUMENTATION_STATUS_CODE: ")
            if code == "0":
                passed.add((status["class"], status["test"]))
                total = int(status["numtests"])
            elif code != "1":
                raise ValueError(f"Failed or skipped test: {status.get('class')}#{status.get('test')}")
            status = {}

    counts = Counter(suite for suite, _ in passed)
    if set(counts) != set(SUITES):
        raise ValueError(f"Unexpected Media3 suite coverage: {dict(counts)}")
    if len(passed) != total or not output.rstrip().endswith("INSTRUMENTATION_CODE: -1"):
        raise ValueError(f"Incomplete Media3 run: {len(passed)} of {total} tests passed")
    return counts


def main():
    # Passing multiple classes through Gradle can silently select only the first.
    result = subprocess.run(
        ["adb", "-s", os.environ["ANDROID_SERIAL"], "shell", "am", "instrument", "-w", "-r",
         "-e", "class", ",".join(SUITES), RUNNER],
        stdout=subprocess.PIPE, encoding="utf-8", errors="replace", timeout=900,
    )
    print(result.stdout)
    result.check_returncode()
    for suite, count in verify(result.stdout).items():
        print(f"{suite}: {count} passed")


if __name__ == "__main__":
    main()
