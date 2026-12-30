// SPDX-License-Identifier: AGPL-3.0-only
import { runInNewContext } from "node:vm";
import { describe, expect, it } from "vitest";
import {
  COLORWAY_STORAGE_KEY,
  COVER_TONE_STORAGE_KEY,
  isNewYearModeActive,
  NEW_YEAR_COLORWAY,
  NEW_YEAR_MODE_STORAGE_KEY,
  NO_FLASH_THEME_SCRIPT,
  THEME_STORAGE_KEY,
  type NewYearMode,
} from "./themeScript";

function renderThemeScript(
  storage: Pick<Storage, "getItem">,
  today = new Date(2027, 5, 1),
  light = false,
) {
  const dataset = {};
  runInNewContext(NO_FLASH_THEME_SCRIPT, {
    document: { documentElement: { dataset }, querySelector: () => null },
    localStorage: storage,
    matchMedia: () => ({ matches: light }),
    Date: class extends Date {
      constructor() {
        super(today.getTime());
      }
    },
  });
  return dataset;
}

describe("New Year palette before hydration", () => {
  it.each([
    [new Date(2026, 10, 30, 23, 59), "auto", false],
    [new Date(2026, 11, 1), "auto", true],
    [new Date(2026, 11, 31, 23, 59), "auto", true],
    [new Date(2027, 0, 1), "auto", true],
    [new Date(2027, 0, 14, 23, 59), "auto", true],
    [new Date(2027, 0, 15), "auto", false],
    [new Date(2027, 5, 1), "on", true],
    [new Date(2027, 0, 1), "off", false],
  ] as const)("matches runtime on %s with %s", (today, mode: NewYearMode, active) => {
    const preferences = new Map([
      [COLORWAY_STORAGE_KEY, "cover"],
      [THEME_STORAGE_KEY, "system"],
      [NEW_YEAR_MODE_STORAGE_KEY, mode],
    ]);
    const dataset = renderThemeScript(
      { getItem: (key) => preferences.get(key) ?? null },
      today,
      true,
    );

    expect(isNewYearModeActive(mode, today)).toBe(active);
    expect(dataset).toEqual({
      theme: "light",
      colorway: "cover",
      ...(active && { newYear: "on" }),
    });
  });

  it("restores the New Year palette with decorations switched off", () => {
    const preferences = new Map([
      [COLORWAY_STORAGE_KEY, NEW_YEAR_COLORWAY],
      [NEW_YEAR_MODE_STORAGE_KEY, "off"],
    ]);
    const dataset = renderThemeScript(
      { getItem: (key) => preferences.get(key) ?? null },
      new Date(2026, 11, 1),
    );
    expect(dataset).toEqual({ theme: "dark", colorway: NEW_YEAR_COLORWAY });
  });

  it("falls back to automatic mode when storage is unavailable or invalid", () => {
    const blocked = {
      getItem: () => {
        throw new Error("storage unavailable");
      },
    };
    const invalid = { getItem: () => "invalid" };
    for (const storage of [blocked, invalid]) {
      const dataset = renderThemeScript(storage, new Date(2026, 11, 1));
      expect(dataset).toEqual({ theme: "dark", colorway: "coffee", newYear: "on" });
      expect(renderThemeScript(storage)).toEqual({ theme: "dark", colorway: "coffee" });
    }
  });
});

describe("restoring saved theme preferences", () => {
  it.each(["dark", "light"] as const)(
    "restores the cover palette in %s mode before art loads",
    (theme) => {
      const preferences = new Map([
        [COLORWAY_STORAGE_KEY, "cover"],
        [THEME_STORAGE_KEY, theme],
      ]);
      const dataset = renderThemeScript({
        getItem: (key) => preferences.get(key) ?? null,
      });
      expect(dataset).toEqual({ theme, colorway: "cover" });
    },
  );
  it.each(["dark", "light"] as const)(
    "restores system %s and artwork glow before hydration with an invalid palette",
    (theme) => {
      const preferences = new Map([
        [COLORWAY_STORAGE_KEY, "constructor"],
        [THEME_STORAGE_KEY, "system"],
        [COVER_TONE_STORAGE_KEY, "off"],
      ]);
      const dataset = renderThemeScript(
        { getItem: (key) => preferences.get(key) ?? null },
        undefined,
        theme === "light",
      );
      expect(dataset).toEqual({ theme, colorway: "coffee", coverTone: "off" });
    },
  );
});
