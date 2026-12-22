// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { GalaxyCamera } from "./galaxyCamera";
import { GalaxyCatalog } from "./galaxyCatalog";
import { minimapProjection, viewFootprint } from "./galaxyMinimap";

const catalog = new GalaxyCatalog(
  [0.1, 0.2, 0.8, 0.9].map((x, i) => ({
    id: String(i),
    x,
    y: 1 - x,
    z: 0.2,
    title: String(i),
    artist: "A",
    plays: 0,
    hasCover: false,
  })),
);

describe("3D overview inset", () => {
  it("fits all the stars and keeps them stationary while the camera turns", () => {
    const project = minimapProjection(catalog);
    const positions = catalog.positions.map(project);
    for (const { x, y } of positions) {
      expect(x).toBeGreaterThanOrEqual(7.99);
      expect(x).toBeLessThanOrEqual(136.01);
      expect(y).toBeGreaterThanOrEqual(7.99);
      expect(y).toBeLessThanOrEqual(88.01);
    }
    const camera = new GalaxyCamera();
    camera.resize(960, 600, catalog.centre, catalog.positions);
    camera.apply(camera.overview());
    const centre = project(camera.target);
    const front = project(camera.lens.position);
    expect(front.x).toBeCloseTo(centre.x);
    expect(front.y).toBeCloseTo(centre.y);
    camera.rotate(0.57, -0.3);
    expect(project(camera.lens.position).x).not.toBeCloseTo(centre.x);
    expect(catalog.positions.map(project)).toEqual(positions);
  });

  it.each([
    [1080, 620],
    [320, 730],
  ])("shows the real field of view at %i by %i", (w, h) => {
    const camera = new GalaxyCamera();
    camera.resize(w, h, catalog.centre, catalog.positions);
    camera.apply(camera.overview());
    camera.rotate(1.25, 0.3);
    camera.pan(40, 100);
    const before = viewFootprint(camera);
    camera.zoomAt(3, { x: w / 2, y: h / 2 });
    const after = viewFootprint(camera);
    expect(after[0].distanceTo(after[1])).toBeCloseTo(before[0].distanceTo(before[1]) / 3);
    const projected = after.map((corner) => corner.project(camera.lens));
    for (const [i, p] of projected.entries()) {
      expect(p.x).toBeCloseTo(i === 0 || i === 3 ? -1 : 1);
      expect(p.y).toBeCloseTo(i < 2 ? 1 : -1);
    }
  });
});
