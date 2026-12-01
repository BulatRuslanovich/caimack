// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useEffect, useState, type CSSProperties } from "react";
import { useNewYearActive } from "@/lib/theme";
import { useMotionVisibility } from "@/lib/useMotionVisibility";

const FIRST_FLURRY_DELAY_MS = 1_800;
const FLURRY_INTERVAL_MS = 75_000;
const FLURRY_DURATION_MS = 24_000;
const GARLAND_SWAGS = 16;
const BULBS_PER_SWAG = 5;

export function NewYearDecorations() {
  const active = useNewYearActive();
  const { reduced, visible } = useMotionVisibility();
  const animated = active && visible && !reduced;

  return (
    <>
      <div aria-hidden="true" className="new-year-garland" data-twinkle={animated ? "" : undefined}>
        {Array.from({ length: GARLAND_SWAGS }, (_, swag) => (
          <div className="new-year-garland-swag" key={swag}>
            {Array.from({ length: BULBS_PER_SWAG }, (_, bulb) => (
              <span className="new-year-garland-bulb" key={bulb} />
            ))}
          </div>
        ))}
      </div>
      {animated && <NewYearSnow />}
    </>
  );
}

function NewYearSnow() {
  const [snowing, setSnowing] = useState(false);

  useEffect(() => {
    let startTimer: number;
    let stopTimer: number | undefined;
    const startFlurry = () => {
      setSnowing(true);
      stopTimer = window.setTimeout(() => setSnowing(false), FLURRY_DURATION_MS);
      startTimer = window.setTimeout(startFlurry, FLURRY_INTERVAL_MS);
    };

    startTimer = window.setTimeout(startFlurry, FIRST_FLURRY_DELAY_MS);
    return () => {
      window.clearTimeout(startTimer);
      window.clearTimeout(stopTimer);
    };
  }, []);

  if (!snowing) return null;

  return (
    <div
      aria-hidden="true"
      className="new-year-snow"
      style={{ "--flurry-duration": `${FLURRY_DURATION_MS}ms` } as CSSProperties}
    />
  );
}
