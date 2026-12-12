// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, describe, expect, it, vi } from "vitest";
import {
  COLORWAY_STORAGE_KEY,
  NEW_YEAR_COLORWAY,
  NEW_YEAR_MODE_STORAGE_KEY,
  THEME_COLORS,
} from "./themeScript";

async function setupTheme(now: Date, desktop = false) {
  vi.resetModules();
  vi.stubEnv("NEXT_PUBLIC_CAIMACK_DESKTOP", desktop ? "1" : "0");
  vi.useFakeTimers();
  vi.setSystemTime(now);

  const preferences = new Map([[COLORWAY_STORAGE_KEY, "cover"]]);
  const dataset: DOMStringMap = {};
  const setAttribute = vi.fn();
  const document = Object.assign(new EventTarget(), {
    documentElement: { dataset },
    querySelector: () => ({ setAttribute }),
    visibilityState: "visible",
  });
  vi.stubGlobal("document", document);
  vi.stubGlobal(
    "window",
    Object.assign(new EventTarget(), {
      setTimeout,
      clearTimeout,
      localStorage: {
        getItem: (key: string) => preferences.get(key) ?? null,
        setItem: (key: string, value: string) => preferences.set(key, value),
      },
    }),
  );

  return { theme: await import("./theme"), dataset, setAttribute, preferences, document };
}

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
});

describe("New Year decorations at runtime", () => {
  it.each([
    [new Date(2026, 10, 30, 23, 59, 59), undefined, "on"],
    [new Date(2027, 0, 14, 23, 59, 59), "on", undefined],
  ] as const)("rechecks the local season at midnight after %s", async (now, before, after) => {
    const { theme, dataset } = await setupTheme(now);
    theme.initializeTheme();
    const stop = theme.watchNewYearTheme();

    expect(dataset.newYear).toBe(before);
    vi.advanceTimersByTime(1_000);
    expect(dataset.newYear).toBe(after);
    expect(dataset.colorway).toBe("cover");

    stop();
    expect(vi.getTimerCount()).toBe(0);
  });

  it("recalculates the season when returning to a background tab", async () => {
    const { theme, dataset, document } = await setupTheme(new Date(2027, 0, 14, 20));
    theme.initializeTheme();
    const stop = theme.watchNewYearTheme();

    expect(dataset.newYear).toBe("on");
    document.visibilityState = "hidden";
    vi.setSystemTime(new Date(2027, 0, 15, 8));
    document.dispatchEvent(new Event("visibilitychange"));
    expect(dataset.newYear).toBe("on");
    document.visibilityState = "visible";
    document.dispatchEvent(new Event("visibilitychange"));
    expect(dataset.newYear).toBeUndefined();
    expect(dataset.colorway).toBe("cover");
    stop();
  });

  it("saves the palette and decorations independently", async () => {
    const { theme, dataset, preferences, setAttribute } = await setupTheme(new Date(2027, 5, 1));
    theme.setTheme("light");
    theme.setNewYearMode("on");
    theme.setColorway("midnight");

    expect(dataset).toEqual({ theme: "light", colorway: "midnight", newYear: "on" });
    expect(preferences.get(NEW_YEAR_MODE_STORAGE_KEY)).toBe("on");
    expect(preferences.get(COLORWAY_STORAGE_KEY)).toBe("midnight");
    expect(setAttribute).toHaveBeenLastCalledWith("content", THEME_COLORS.midnight.light);

    theme.setColorway(NEW_YEAR_COLORWAY);
    theme.setNewYearMode("off");
    expect(dataset).toEqual({ theme: "light", colorway: NEW_YEAR_COLORWAY });
    expect(preferences.get(NEW_YEAR_MODE_STORAGE_KEY)).toBe("off");
    expect(setAttribute).toHaveBeenLastCalledWith("content", THEME_COLORS[NEW_YEAR_COLORWAY].light);
  });

  it("restores the previous palette when the winter palette is switched off", async () => {
    const { theme, dataset, preferences } = await setupTheme(new Date(2026, 11, 12));
    theme.setColorway("plum");
    theme.setWinterColorway(true);
    expect(dataset.colorway).toBe(NEW_YEAR_COLORWAY);
    theme.setNewYearMode("off");
    theme.setWinterColorway(false);
    expect(dataset.colorway).toBe("plum");
    expect(preferences.get(COLORWAY_STORAGE_KEY)).toBe("plum");
  });

  it("keeps the desktop palette during the season", async () => {
    const { theme, dataset, preferences } = await setupTheme(new Date(2026, 11, 1), true);
    preferences.set(NEW_YEAR_MODE_STORAGE_KEY, "on");
    theme.initializeTheme();
    const stop = theme.watchNewYearTheme();

    expect(dataset.colorway).toBe("cover");
    expect(dataset.newYear).toBeUndefined();
    expect(vi.getTimerCount()).toBe(0);
    stop();
  });
});
