// SPDX-License-Identifier: AGPL-3.0-only
import { describe, expect, it } from "vitest";
import type { MapPoint } from "@/lib/types";
import { buildStarfield } from "./starfield";

const point = (id: number, x: number, y: number): MapPoint => ({
  id: String(id),
  x,
  y,
  title: `Track ${id}`,
  artist: "Artist",
  hasCover: false,
  plays: 0,
});

describe("library starfield", () => {
  it("preserves all track coordinates and gives stars stable identities when data is reordered", () => {
    const points = [point(1, 0.2, 0.3), point(2, 0.6, 0.8), point(3, 0.8, 0.2)];
    const before = points.map((p) => ({ ...p }));
    const first = buildStarfield(points),
      reversed = buildStarfield([...points].reverse());
    expect(points).toEqual(before);
    expect(first.stars).toHaveLength(points.length);
    expect([...first.stars].reverse()).toEqual(reversed.stars);
    expect(first.density).toEqual(reversed.density);
  });
  it("handles empty, singleton and invalid-coordinate data without creating non-finite field values", () => {
    for (const points of [[], [point(1, 0.5, 0.5)], [point(1, NaN, Infinity)]]) {
      const field = buildStarfield(points);
      expect([...field.density].every((v) => Number.isFinite(v) && v >= 0 && v <= 1)).toBe(true);
      expect(field.stars.every((star) => Number.isFinite(star.tint))).toBe(true);
    }
  });
});
