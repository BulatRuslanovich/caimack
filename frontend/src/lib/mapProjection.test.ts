// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, expect, it, vi } from "vitest";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.resetModules();
});

function browser(webGl: boolean) {
  const values = new Map<string, string>();
  const context = { getExtension: () => null };
  vi.stubGlobal("document", {
    createElement: () => ({ getContext: () => (webGl ? context : null) }),
  });
  vi.stubGlobal("window", {
    localStorage: {
      getItem: (key: string) => values.get(key) ?? null,
      setItem: (key: string, value: string) => values.set(key, value),
    },
  });
}

it("remembers a 2D preference while keeping the switch back to 3D", async () => {
  browser(true);
  const { initialMapMode, saveMapProjection } = await import("./mapProjection");
  expect(initialMapMode()).toEqual({ projection: "3d", canUse3d: true });
  saveMapProjection("2d");
  expect(initialMapMode()).toEqual({ projection: "2d", canUse3d: true });
  saveMapProjection("3d");
  expect(initialMapMode()).toEqual({ projection: "3d", canUse3d: true });
});

it("falls back to 2D when the saved 3D projection is unavailable", async () => {
  browser(false);
  const { initialMapMode, saveMapProjection } = await import("./mapProjection");
  saveMapProjection("3d");
  expect(initialMapMode()).toEqual({ projection: "2d", canUse3d: false });
});
