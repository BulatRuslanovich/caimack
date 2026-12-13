// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { isDesktop } from "@/desktop/runtime";
import { readStored, writeStored } from "@/lib/storage";
import type { CoverTone } from "./coverTone";
import {
  COLORWAY_STORAGE_KEY,
  COLORWAYS,
  COVER_TONE_STORAGE_KEY,
  DEFAULT_COLORWAY,
  isNewYearModeActive,
  NEW_YEAR_COLORWAY,
  NEW_YEAR_MODE_STORAGE_KEY,
  PALETTES,
  THEME_COLORS,
  THEME_STORAGE_KEY,
  type Colorway,
  type NewYearMode,
  type Palette,
} from "./themeScript";
import { parseWinter, preset, WINTER_KEY, winterTokens, type Winter } from "./winter";
import { backdropRgb } from "./visuals/playerBackdrop";

export const THEME_CHOICES = ["system", ...PALETTES] as const;

export type ThemeChoice = (typeof THEME_CHOICES)[number];

const LIGHT_QUERY = "(prefers-color-scheme: light)";

let choice: ThemeChoice | null = null;

let colorway: Colorway | null = null;

let newYearMode: NewYearMode | null = null;

const defaultWinter = preset("cozy");
let winter: Winter | null = null;
function getWinter() {
  return (winter ??= parseWinter(readStored(WINTER_KEY)));
}

export function useWinter() {
  return useSyncExternalStore(subscribe, getWinter, () => defaultWinter);
}

export function setWinter(next: Winter) {
  winter = next;
  writeStored(WINTER_KEY, winterTokens(next));
  apply();
  notify();
}

let coverTone: boolean | null = null;

let coverPaletteSeed: ReturnType<typeof backdropRgb> | null = null;

const listeners = new Set<() => void>();

function isChoice(value: string | null): value is ThemeChoice {
  return value !== null && (THEME_CHOICES as readonly string[]).includes(value);
}

function isColorway(value: string | null): value is Colorway {
  return value !== null && (COLORWAYS as readonly string[]).includes(value);
}

function resolve(value: ThemeChoice): Palette {
  if (value !== "system") return value;

  return window.matchMedia(LIGHT_QUERY).matches ? "light" : "dark";
}

function decorationsActive(date: Date): boolean {
  return !isDesktop && isNewYearModeActive(getNewYearMode(), date);
}

function apply(date = new Date()): void {
  const palette = resolve(getChoice());
  const root = document.documentElement;
  const colorway = getColorway();

  root.dataset.theme = palette;
  root.dataset.colorway = colorway;
  const tokens = winterTokens(getWinter());
  if (tokens !== "cozy") root.dataset.winter = tokens;
  else delete root.dataset.winter;
  if (decorationsActive(date)) root.dataset.newYear = "on";
  else delete root.dataset.newYear;
  if (getCoverTone()) delete root.dataset.coverTone;
  else root.dataset.coverTone = "off";
  document
    .querySelector('meta[name="theme-color"]')
    ?.setAttribute("content", THEME_COLORS[colorway][palette]);
}

export function initializeTheme(): void {
  apply();
}

function notify(): void {
  listeners.forEach((listener) => listener());
}

export function watchSystemTheme(): () => void {
  const media = window.matchMedia(LIGHT_QUERY);
  const onSystemChange = () => {
    if (getChoice() !== "system") return;

    apply();
    notify();
  };

  // The OS can change between the inline script and hydration.
  media.addEventListener("change", onSystemChange);
  onSystemChange();
  return () => media.removeEventListener("change", onSystemChange);
}

export function watchNewYearTheme(): () => void {
  if (isDesktop) return () => {};

  let midnightTimer: number;
  const refresh = () => {
    const now = new Date();
    if ((document.documentElement.dataset.newYear === "on") !== decorationsActive(now)) {
      apply(now);
    }
    // January 1 falls inside the season, even when the decorations stay on.
    notify();

    const nextMidnight = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
    window.clearTimeout(midnightTimer);
    midnightTimer = window.setTimeout(refresh, nextMidnight.getTime() - now.getTime());
  };
  const onVisibilityChange = () => {
    if (document.visibilityState === "visible") refresh();
  };

  refresh();
  document.addEventListener("visibilitychange", onVisibilityChange);
  window.addEventListener("pageshow", refresh);
  return () => {
    window.clearTimeout(midnightTimer);
    document.removeEventListener("visibilitychange", onVisibilityChange);
    window.removeEventListener("pageshow", refresh);
  };
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

function getChoice(): ThemeChoice {
  if (choice === null) {
    const saved = readStored(THEME_STORAGE_KEY);
    choice = isChoice(saved) ? saved : "dark";
  }
  return choice;
}

function getColorway(): Colorway {
  if (colorway === null) {
    const saved = readStored(COLORWAY_STORAGE_KEY);
    colorway = isColorway(saved) ? saved : DEFAULT_COLORWAY;
  }
  return colorway;
}

function getNewYearMode(): NewYearMode {
  if (newYearMode === null) {
    const saved = readStored(NEW_YEAR_MODE_STORAGE_KEY);
    newYearMode = saved === "on" || saved === "off" ? saved : "auto";
  }
  return newYearMode;
}

function getCoverTone(): boolean {
  coverTone ??= readStored(COVER_TONE_STORAGE_KEY) !== "off";
  return coverTone;
}

function getSnapshot(): Palette {
  return resolve(getChoice());
}

export function setTheme(next: ThemeChoice): void {
  choice = next;
  apply();

  writeStored(THEME_STORAGE_KEY, next);

  notify();
}

const PRE_WINTER_COLORWAY_KEY = "music-streaming.pre-winter-colorway";

export function setWinterColorway(enabled: boolean): void {
  const current = getColorway();
  if (enabled === (current === NEW_YEAR_COLORWAY)) return;
  if (enabled) {
    writeStored(PRE_WINTER_COLORWAY_KEY, current);
    setColorway(NEW_YEAR_COLORWAY);
  } else {
    const saved = readStored(PRE_WINTER_COLORWAY_KEY);
    setColorway(isColorway(saved) && saved !== NEW_YEAR_COLORWAY ? saved : DEFAULT_COLORWAY);
  }
}

export function setColorway(next: Colorway): void {
  colorway = next;
  apply();

  writeStored(COLORWAY_STORAGE_KEY, next);

  notify();
}

export function setNewYearMode(next: NewYearMode): void {
  newYearMode = next;
  apply();

  writeStored(NEW_YEAR_MODE_STORAGE_KEY, next);

  notify();
}

export function setCoverTone(next: boolean): void {
  coverTone = next;
  apply();

  writeStored(COVER_TONE_STORAGE_KEY, next ? null : "off");

  notify();
}

export function setCoverPaletteTone(tone: CoverTone | null): void {
  const seed =
    tone && backdropRgb({ ...tone, lightness: 0.66, chroma: Math.min(tone.chroma * 1.4, 0.22) });
  if (seed?.join(" ") === coverPaletteSeed?.join(" ")) return;

  const root = document.documentElement;
  if (seed) {
    root.dataset.coverPalette = coverPaletteSeed ? "changing" : "ready";
    root.style.setProperty("--cover-palette-seed", `rgb(${seed.join(" ")})`);
  } else {
    delete root.dataset.coverPalette;
    root.style.removeProperty("--cover-palette-seed");
  }
  coverPaletteSeed = seed;
}

export function useTheme(): Palette {
  return useSyncExternalStore(subscribe, getSnapshot, () => "dark");
}

export function useThemeChoice(): ThemeChoice {
  return useSyncExternalStore(subscribe, getChoice, () => "dark");
}

export function useColorway(): Colorway {
  return useSyncExternalStore(subscribe, getColorway, () => DEFAULT_COLORWAY);
}

export function useNewYearMode(): NewYearMode {
  return useSyncExternalStore(subscribe, getNewYearMode, () => "auto");
}

export function useNewYearActive(): boolean {
  return useSyncExternalStore(
    subscribe,
    () => document.documentElement.dataset.newYear === "on",
    () => false,
  );
}

export function useGreetingYear() {
  return useSyncExternalStore(
    subscribe,
    () => {
      const now = new Date();
      return now.getMonth() === 0 && now.getDate() === 1 ? now.getFullYear() - 1 : null;
    },
    () => null,
  );
}

export function useCoverToneEnabled(): boolean {
  return useSyncExternalStore(subscribe, getCoverTone, () => true);
}
