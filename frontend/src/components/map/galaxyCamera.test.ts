// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { Spherical, Vector3 } from "three";
import { flightPoint, flightView, GalaxyCamera } from "./galaxyCamera";
import { easeInOut } from "@/lib/libraryMap";
import { MAX_DISTANCE, MIN_DISTANCE } from "./galaxyMath";

const positions = [-0.5, 0.5].flatMap((x) =>
  [-0.4, 0.4].flatMap((y) => [-0.3, 0.3].map((z) => new Vector3(x, y, z))),
);

function setup(width = 1000, height = 620) {
  const camera = new GalaxyCamera();
  camera.resize(width, height, new Vector3(), positions);
  camera.apply(camera.overview());
  return camera;
}

describe("3D map camera", () => {
  it.each([
    [1000, 620],
    [320, 760],
    [1280, 260],
  ])("keeps all tracks in view at %i by %i", (width, height) => {
    const camera = setup(width, height);
    for (const point of positions) {
      const { x, y } = camera.project()(point)!;
      expect(x).toBeGreaterThan(0.07 * width);
      expect(x).toBeLessThan(0.93 * width);
      expect(y).toBeGreaterThan(0.1 * height);
      expect(y).toBeLessThan(0.9 * height);
    }
  });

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

  it("frames denser neighbourhoods more tightly and respects portrait width", () => {
    const star = positions[0];
    const landscape = setup();
    const portrait = setup(320, 620);
    const close = landscape.focus(star, 0.02);
    expect(close.offset.radius).toBeLessThan(landscape.focus(star, 0.065).offset.radius);
    expect(portrait.focus(star, 0.02).offset.radius).toBeGreaterThan(close.offset.radius);
    landscape.apply(close);
    const at = landscape.project()(star)!;
    expect(at.x).toBeCloseTo(500);
    expect(at.y).toBeCloseTo(310);
  });

  it("lifts between distant stops and takes the short way around the azimuth seam", () => {
    const from = { target: new Vector3(), offset: new Spherical(0.12, 1, Math.PI - 0.1) };
    const to = { target: new Vector3(0.8, 0, 0), offset: new Spherical(0.12, 1, -Math.PI + 0.1) };
    const middle = flightView(from, to, 0.5);
    expect(middle.offset.radius).toBeGreaterThan(0.8);
    expect(middle.target.x).toBeCloseTo(0.4);
    expect(middle.offset.theta).toBeCloseTo(Math.PI);
    expect(flightView(from, from, 0.5).offset.radius).toBeCloseTo(0.12);
  });

  it("follows the same arc as the trail on automatic flights and lands on the requested song", () => {
    const camera = setup();
    const from = camera.focus(positions[0], 0.1);
    const to = camera.focus(positions[6], 0.1);
    expect(flightView(from, to, 0, true).target).toEqual(from.target);
    expect(flightView(from, to, 1, true).target).toEqual(to.target);
    const curved = flightView(from, to, 0.42, true).target;
    expect(curved).toEqual(flightPoint(from.target, to.target, easeInOut(0.42)));
    const straight = flightView(from, to, 0.42).target;
    expect(curved.distanceTo(straight)).toBeGreaterThan(0.01);
    expect(curved.sub(straight).dot(to.target.clone().sub(from.target))).toBeCloseTo(0);
  });
});
