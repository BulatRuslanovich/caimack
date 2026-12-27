// SPDX-License-Identifier: AGPL-3.0-only

export const EQ_BANDS = [31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000] as const;
export const EQ_Q = Math.SQRT2;

export function filterType(band: number): BiquadFilterType {
  return band === 0 ? "lowshelf" : band === EQ_BANDS.length - 1 ? "highshelf" : "peaking";
}

// Evaluate the target response, independent of the current AudioParam ramp.
// The bilinear transform maps frequency to tan(pi*f/fs). Using squared
// magnitudes avoids complex arithmetic and cancellation at low frequencies.
// https://www.w3.org/TR/audio-eq-cookbook/
function responseAt(gains: readonly number[], sampleRate: number) {
  const nyquist = sampleRate / 2;
  const bands = EQ_BANDS.flatMap((hz, index) => {
    const gain = gains[index];
    if (!gain || hz >= nyquist) return [];
    const a2 = 10 ** (gain / 20);
    const center = Math.tan((Math.PI * hz) / sampleRate);
    return [{ type: filterType(index), a2, center }];
  });
  return (hz: number) => {
    const frequency = Math.tan((Math.PI * Math.min(hz, nyquist)) / sampleRate);
    let power = 1;
    for (const { type, a2, center } of bands) {
      const r = (frequency / center) ** 2;
      if (type === "peaking") {
        const offset = (1 - r) ** 2;
        const width = r / (EQ_Q * EQ_Q);
        power *= (offset + width * a2) / (offset + width / a2);
      } else if (type === "lowshelf") {
        power *= (a2 * (a2 + r * r)) / (1 + a2 * r * r);
      } else {
        power *= (a2 * (1 + a2 * r * r)) / (a2 + r * r);
      }
    }
    return 10 * Math.log10(power);
  };
}

// Each band occupies one column, with the control centred in the column.
export function frequencyAt(column: number): number {
  const i = Math.max(0, Math.min(EQ_BANDS.length - 2, Math.floor(column)));
  return EQ_BANDS[i] * (EQ_BANDS[i + 1] / EQ_BANDS[i]) ** (column - i);
}

function calculateResponse(gains: readonly number[], sampleRate: number) {
  const db = responseAt(gains, sampleRate);
  const curve: number[] = [];
  let peak = -Infinity;
  // Include the shelf tails outside the chart, right up to Nyquist.
  const steps = 96;
  for (let i = -4 * steps; i <= (EQ_BANDS.length - 0.5) * steps; i++) {
    const gain = db(frequencyAt(i / steps));
    peak = Math.max(peak, gain);
    if (i >= -steps / 2 && i % 4 === 0) curve.push(gain);
  }
  for (let hz = frequencyAt(EQ_BANDS.length - 0.5); hz < sampleRate / 2; hz *= 1.005) {
    peak = Math.max(peak, db(hz));
  }
  peak = Math.max(peak, db(0), db(sampleRate / 2));
  // Round attenuation outwards. Ignore floating-point noise at exact tenths.
  return { curve, peakDb: Math.ceil(peak * 10 - 1e-8) / 10 || 0 };
}

// The audio graph and settings share immutable gain arrays. Reuse the same
// response when only the preamp, headroom or an unrelated setting changes.
const responses = new WeakMap<
  readonly number[],
  ReturnType<typeof calculateResponse> & { sampleRate: number }
>();

export function equalizerResponse(gains: readonly number[], sampleRate = 48_000) {
  const cached = responses.get(gains);
  if (cached?.sampleRate === sampleRate) return cached;
  const result = { ...calculateResponse(gains, sampleRate), sampleRate };
  responses.set(gains, result);
  return result;
}
