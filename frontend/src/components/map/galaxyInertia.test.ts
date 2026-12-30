// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { GalaxyInertia } from "./galaxyInertia";

function gesture(spin = false) {
  const inertia = new GalaxyInertia();
  inertia.sample(40, -30, spin, 0);
  inertia.sample(40, -30, spin, 16);
  return inertia;
}

describe("3D drag inertia", () => {
  it.each([
    [false, 44],
    [true, 26],
  ] as const)("limits travel and decays independently of frame rate (rotate=%s)", (spin, limit) => {
    const inertia = gesture(spin);
    inertia.release(17);
    const start = inertia.step(87);
    const middle = inertia.step(157);
    const end = inertia.step(227);
    expect(start.spin).toBe(spin);
    expect(start.dx).toBeGreaterThan(middle.dx);
    expect(middle.dx).toBeGreaterThan(end.dx);
    expect(inertia.active).toBe(false);
    const x = start.dx + middle.dx + end.dx;
    const y = start.dy + middle.dy + end.dy;
    expect(Math.hypot(x, y)).toBeCloseTo(limit);
    expect(x / y).toBeCloseTo(-4 / 3);
    const slow = gesture(spin);
    slow.release(17);
    expect(slow.step(500).dx).toBeCloseTo(x);
  });
  it("does not coast from a single sample or a paused hand and stops on new input", () => {
    const inertia = gesture();
    inertia.release(150);
    expect(inertia.active).toBe(false);
    inertia.sample(34, 12, false, 160);
    inertia.release(161);
    expect(inertia.active).toBe(false);
    const moving = gesture();
    moving.release(20);
    expect(moving.active).toBe(true);
    moving.stop();
    expect(moving.active).toBe(false);
  });
});
