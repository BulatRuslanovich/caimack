// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { Spherical, Vector3 } from "three";
import { flightView, GalaxyCamera } from "./galaxyCamera";
import { MAX_DISTANCE, MIN_DISTANCE } from "./galaxyMath";

const positions = [-0.5, 0.5].flatMap((x) =>
  [-0.4, 0.4].flatMap((y) => [-0.3, 0.3].map((z) => new Vector3(x, y, z))),
);

function setup() {
  const camera = new GalaxyCamera();
  camera.resize(1000, 620, new Vector3(), positions);
  camera.apply(camera.overview());
  return camera;
}

describe("3D map camera", () => {
  it("keeps the selected star in place while rotating and zooming off centre", () => {
    const camera = setup();
    const star = positions[1];
    const before = camera.project()(star)!;
    camera.rotate(1.7, -0.3, star);
    camera.zoomAt(2, before, star);
    const after = camera.project()(star)!;
    expect(after.x).toBeCloseTo(before.x);
    expect(after.y).toBeCloseTo(before.y);
    expect(after.depth).toBeCloseTo(before.depth / 2);
  });

  it("drags in screen pixels and clamps the zoom and vertical rotation", () => {
    const camera = setup();
    camera.pan(40, -30);
    const p = camera.project()(new Vector3())!;
    expect(p.x).toBeCloseTo(540);
    expect(p.y).toBeCloseTo(280);
    camera.rotate(0, -100);
    expect(camera.snapshot().offset.phi).toBeGreaterThan(0);
    camera.zoomAt(10000, p);
    expect(camera.distance).toBe(MIN_DISTANCE);
    camera.zoomAt(0.0001, p);
    expect(camera.distance).toBe(MAX_DISTANCE);
  });

  it("takes the short way around the azimuth seam", () => {
    const from = { target: new Vector3(), offset: new Spherical(0.12, 1, Math.PI - 0.1) };
    const to = { target: new Vector3(0.8, 0, 0), offset: new Spherical(0.12, 1, -Math.PI + 0.1) };
    const middle = flightView(from, to, 0.5);
    expect(middle.target.x).toBeCloseTo(0.4);
    expect(middle.offset.theta).toBeCloseTo(Math.PI);
    expect(flightView(from, from, 0.5).offset.radius).toBeCloseTo(0.12);
  });

  it("automatic navigation starts and ends at the requested tracks", () => {
    const camera = setup();
    const from = camera.focus(positions[0], 0.1);
    const to = camera.focus(positions[6], 0.1);
    expect(flightView(from, to, 0, true).target).toEqual(from.target);
    expect(flightView(from, to, 1, true).target).toEqual(to.target);
  });
});
