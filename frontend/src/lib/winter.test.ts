// SPDX-License-Identifier: AGPL-3.0-only

import { runInNewContext } from "node:vm";
import { describe, expect, it } from "vitest";
import { NO_FLASH_THEME_SCRIPT } from "./themeScript";
import {
  effects,
  levels,
  parseWinter,
  preset,
  pressingFilter,
  recordedMinutes,
  WINTER_KEY,
  winterTokens,
} from "./winter";

describe("winter settings", () => {
  it("uses the same custom effects at first paint and after hydration", () => {
    for (const level of levels) {
      for (const key of effects) {
        const settings = preset(level);
        settings[key] = !settings[key];
        const value = winterTokens(settings);
        expect(parseWinter(value)).toEqual(settings);
        const dataset: DOMStringMap = {};
        runInNewContext(NO_FLASH_THEME_SCRIPT, {
          document: { documentElement: { dataset }, querySelector: () => null },
          localStorage: { getItem: (name: string) => (name === WINTER_KEY ? value : null) },
        });
        expect(dataset.winter).toBe(value);
      }
    }
  });

  it("falls back to cozy and keeps only vinyl in minimal mode", () => {
    expect(parseWinter(null)).toEqual(preset("cozy"));
    expect(parseWinter("festive no-unknown")).toEqual(preset("cozy"));
    expect(winterTokens(preset("minimal"))).toBe("minimal no-garland no-snow no-drifts");
  });

  it("uses one pressing across tracks and the album page", () => {
    expect(pressingFilter({ id: "one", albumId: "album" })).toBe(pressingFilter({ id: "album" }));
    expect(
      new Set(Array.from({ length: 10 }, (_, i) => pressingFilter({ id: String(i) }))).size,
    ).toBe(5);
  });

  it("counts only recorded days from the previous year across week boundaries", () => {
    expect(
      recordedMinutes(
        [
          { startDate: "2025-12-29", daySeconds: [1000, 1000, 1000, 30, 0, 0, 0] },
          { startDate: "2026-12-28", daySeconds: [0, 60, 30, 60, 500, 500, 500] },
        ],
        2026,
      ),
    ).toBe(3);
  });
});
