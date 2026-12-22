// SPDX-License-Identifier: AGPL-3.0-only

import type { MapPoint } from "@/lib/types";
import { describe, expect, it } from "vitest";
import { GalaxyCatalog } from "./galaxyCatalog";

function island(z: number) {
  return Array.from({ length: 9 }, (_, i): MapPoint => ({
    id: z + "-" + i,
    x: 0.46 + i / 100,
    y: 0.5,
    z,
    title: "Song " + i,
    artist: "Artist",
    genre: "Jazz",
    plays: i,
    hasCover: false,
  }));
}

describe("sound regions and the 3D tour", () => {
  it("finds distinct regions in depth and highlights only real songs near their centres", () => {
    const a = island(0.1);
    const b = island(0.9);
    const catalog = new GalaxyCatalog([...a, ...b]);
    for (const island of [a, b]) {
      const tints = new Set(island.map((p) => catalog.byId.get(p.id)?.tint));
      expect(tints.size).toBe(1);
    }
    expect(catalog.stars[0].tint).not.toEqual(catalog.stars[9].tint);
    expect(catalog.stars.filter((s) => s.beacon).map((s) => s.point)).toEqual([a[4], b[4]]);
  });

  it("interleaves regions and visits every song once, regardless of play counts and input order", () => {
    const points = [...island(0.15), ...island(0.85)];
    const { stops } = new GalaxyCatalog(points);
    expect(stops).toHaveLength(points.length);
    expect(new Set(stops.map((s) => s.point))).toEqual(new Set(points));
    for (let i = 1; i < stops.length; i++) expect(stops[i - 1].tint).not.toEqual(stops[i].tint);
    const second = new GalaxyCatalog(
      [...points].reverse().map((point) => ({ ...point, genre: "Rock", plays: 200 - point.plays })),
    );
    const sequence = (stars: typeof stops) => stars.map((s) => [s.point.id, s.tint, s.beacon]);
    expect(sequence(second.stops)).toEqual(sequence(stops));
  });

  it("keeps all tracks at coincident positions without inventing separate groups", () => {
    const points = island(0.5).map((point) => ({ ...point, x: 0.5 }));
    const catalog = new GalaxyCatalog(points);
    expect(catalog.stops).toHaveLength(points.length);
    expect(catalog.stars.filter((s) => s.beacon)).toHaveLength(1);
    expect(catalog.neighbourhood(catalog.stars[0]).stars).toEqual([]);
  });
});
