// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { EQ_BANDS, EQ_PRESETS, equalizerState, effectivePreamp } from "./equalizer-model";
import { equalizerResponse } from "./equalizer-response";

describe("equalizer settings", () => {
  it("migrates five-band settings along the logarithmic frequency scale", () => {
    const state = equalizerState({ enabled: true, gains: [6, 4, 0, -3, -6] });
    expect(state.enabled).toBe(true);
    expect(state.gains).toEqual([6, 6, 5, 4, 2, 0, -2, -3, -5, -6]);
    expect(state.preampDb).toBe(0);
    expect(state.autoHeadroom).toBe(true);
  });

  it("rejects malformed settings and clamps every saved gain", () => {
    expect(equalizerState(null).gains).toEqual(EQ_PRESETS.flat);
    const state = equalizerState({
      enabled: "yes",
      gains: [99, -99, NaN, Infinity, "4", 1.8, 0, 0, 0, 0],
      preampDb: 99,
    });
    expect(state.enabled).toBe(false);
    expect(state.gains).toEqual([12, -12, 0, 0, 0, 2, 0, 0, 0, 0]);
    expect(state.preampDb).toBe(12);
    expect(equalizerState({ gains: { 0: 8 } }).gains).toEqual(EQ_PRESETS.flat);
  });

  it("reserves headroom while respecting a lower manual preamp", () => {
    const state = equalizerState({ enabled: true, gains: EQ_PRESETS.bass, preampDb: 3 });
    expect(effectivePreamp(state)).toBe(-6.2);
    expect(effectivePreamp({ ...state, preampDb: -9 })).toBe(-9);
    expect(effectivePreamp({ ...state, autoHeadroom: false })).toBe(3);
    expect(effectivePreamp({ ...state, enabled: false })).toBe(0);
  });

  it("preserves half steps, clamps extra headroom and ignores it on bypass", () => {
    const state = equalizerState({
      enabled: true,
      gains: [-0.7, 1.6, ...Array(8).fill(0)],
      preampDb: 0.5,
      reserveDb: 4,
    });
    expect(state.gains.slice(0, 2)).toEqual([-0.5, 1.5]);
    expect(state.reserveDb).toBe(3);
    expect(effectivePreamp(state)).toBeLessThanOrEqual(-4.4);
    expect(effectivePreamp({ ...state, autoHeadroom: false })).toBe(0.5);
    expect(effectivePreamp({ ...state, enabled: false })).toBe(0);
  });

  it.each([44100, 48000, 96000])("covers overlapping bands and shelf tails at %i Hz", (rate) => {
    const gains = Array(10).fill(12);
    const boosted = equalizerState({ enabled: true, gains });
    const response = equalizerResponse(boosted.gains, rate);
    expect(response.peakDb).toBeGreaterThan(12);
    expect(Math.max(...response.curve) + effectivePreamp(boosted, rate)).toBeLessThanOrEqual(1e-8);
    const low = equalizerResponse([6, ...Array(9).fill(0)], rate);
    expect(low.peakDb).toBe(6);
    expect(low.curve[(low.curve.length - 1) / 20]).toBeCloseTo(3, 5);
    const high = equalizerResponse([...Array(9).fill(0), 8], rate);
    expect(high.peakDb).toBe(8);
    expect(high.curve[((high.curve.length - 1) * 19) / 20]).toBeCloseTo(4, 5);
    expect(equalizerResponse(EQ_PRESETS.flat, rate).curve.every((v) => v === 0)).toBe(true);
  });

  it("provides ten independent bands in every preset", () => {
    expect(EQ_BANDS).toHaveLength(10);
    for (const gains of Object.values(EQ_PRESETS)) expect(gains).toHaveLength(10);
  });
});
