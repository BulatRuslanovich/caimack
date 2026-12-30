# SPDX-License-Identifier: AGPL-3.0-only
"""Run after changing the landing tracks. Requires ffmpeg."""

import array
import json
import math
import subprocess
from pathlib import Path

LANDING = Path(__file__).resolve().parents[2] / "landing"
RATE = 10


def levels(path):
    pcm = subprocess.check_output([
        "ffmpeg", "-v", "error", "-i", str(path), "-ac", "1",
        "-ar", "16000", "-f", "s16le", "-",
    ])
    samples = array.array("h", pcm)
    window = 16000 // RATE
    power = [
        math.sqrt(sum(x * x for x in samples[i:i + window]) / window)
        for i in range(0, len(samples), window)
    ]
    peak = max(power) or 1
    return [round(100 * value / peak) for value in power]


if __name__ == "__main__":
    data = {"rate": RATE}
    for path in sorted(LANDING.rglob("*.mp3")):
        data[path.name] = levels(path)
    (LANDING / "demo/levels.json").write_text(json.dumps(data, separators=(",", ":")) + "\n")
