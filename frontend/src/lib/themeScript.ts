// SPDX-License-Identifier: AGPL-3.0-only

import { WINTER_KEY } from "./winter";

export const THEME_STORAGE_KEY = "music-streaming.theme";

export const COLORWAY_STORAGE_KEY = "music-streaming.colorway";

export const COVER_TONE_STORAGE_KEY = "music-streaming.cover-tone";

export const NEW_YEAR_MODE_STORAGE_KEY = "music-streaming.new-year-mode";

export const NEW_YEAR_MODES = ["auto", "on", "off"] as const;

export type NewYearMode = (typeof NEW_YEAR_MODES)[number];

export const NEW_YEAR_COLORWAY = "new-year";

const NEW_YEAR_SEASON = { startMonth: 11, endMonth: 0, endDay: 14 };

export function isNewYearModeActive(mode: NewYearMode, date: Date): boolean {
  if (mode !== "auto") return mode === "on";

  const month = date.getMonth();
  return (
    month === NEW_YEAR_SEASON.startMonth ||
    (month === NEW_YEAR_SEASON.endMonth && date.getDate() <= NEW_YEAR_SEASON.endDay)
  );
}

export const PALETTES = ["dark", "light"] as const;

export type Palette = (typeof PALETTES)[number];

export const COLORWAYS = [
  "coffee",
  "graphite",
  "midnight",
  "plum",
  "studio",
  "dodo",
  "lagoon",
  "iris",
  "cover",
  NEW_YEAR_COLORWAY,
] as const;

export type Colorway = (typeof COLORWAYS)[number];

export const DEFAULT_COLORWAY: Colorway = "coffee";

const COFFEE_COLORS = { dark: "#161515", light: "#f7f5f1" };

export const THEME_COLORS: Record<Colorway, Record<Palette, string>> = {
  coffee: COFFEE_COLORS,
  graphite: { dark: "#000000", light: "#eeeeee" },
  midnight: { dark: "#0f1726", light: "#e7eef9" },
  plum: { dark: "#241a2f", light: "#f2e9f3" },
  studio: { dark: "#121b17", light: "#eff2ea" },
  dodo: { dark: "#191817", light: "#f8f5f2" },
  lagoon: { dark: "#101c20", light: "#eef5f4" },
  iris: { dark: "#141521", light: "#f3f3fb" },
  cover: COFFEE_COLORS,
  [NEW_YEAR_COLORWAY]: { dark: "#10251f", light: "#eaf2ed" },
};

export const NO_FLASH_THEME_SCRIPT = `try {
  function readThemePreference(key) {
    try { return localStorage.getItem(key); } catch (e) { return null; }
  }
  var colors = ${JSON.stringify(THEME_COLORS)};
  var saved = readThemePreference("${THEME_STORAGE_KEY}");
  var palette = saved === "system"
    ? (matchMedia("(prefers-color-scheme: light)").matches ? "light" : "dark")
    : saved;
  if (palette !== "dark" && palette !== "light") palette = "dark";
  var colorway = readThemePreference("${COLORWAY_STORAGE_KEY}");
  if (!${JSON.stringify(COLORWAYS)}.includes(colorway)) colorway = "${DEFAULT_COLORWAY}";
  var newYearMode = readThemePreference("${NEW_YEAR_MODE_STORAGE_KEY}");
  var winter = readThemePreference("${WINTER_KEY}");
  if (winter && /^(minimal|cozy|festive)( no-garland)?( no-snow)?( no-vinyl)?( no-drifts)?$/.test(winter))
    document.documentElement.dataset.winter = winter;
  var today = new Date();
  var season = ${JSON.stringify(NEW_YEAR_SEASON)};
  var month = today.getMonth();
  if (newYearMode === "on" || (newYearMode !== "off" && (
    month === season.startMonth || (month === season.endMonth && today.getDate() <= season.endDay)
  ))) document.documentElement.dataset.newYear = "on";
  document.documentElement.dataset.theme = palette;
  document.documentElement.dataset.colorway = colorway;
  var density = readThemePreference("music-streaming.library-density");
  if (density === "compact" || density === "spacious") document.documentElement.dataset.libraryDensity = density;
  if (readThemePreference("${COVER_TONE_STORAGE_KEY}") === "off") document.documentElement.dataset.coverTone = "off";
  var meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute("content", colors[colorway][palette]);
} catch (e) {}`;
