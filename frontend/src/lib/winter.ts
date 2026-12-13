// SPDX-License-Identifier: AGPL-3.0-only

import type { ListeningWeek } from "./types";

export const WINTER_KEY = "music-streaming.winter";
export const levels = ["minimal", "cozy", "festive"] as const;
export const effects = ["garland", "snow", "vinyl", "drifts"] as const;
export type Level = (typeof levels)[number];
export type Winter = { level: Level } & Record<(typeof effects)[number], boolean>;

export function preset(level: Level): Winter {
  const scenery = level !== "minimal";
  return { level, garland: scenery, snow: scenery, vinyl: true, drifts: scenery };
}

// Space-separated tokens can also be applied by the pre-paint theme script.
export function winterTokens(settings: Winter) {
  return [
    settings.level,
    ...effects.filter((key) => !settings[key]).map((key) => "no-" + key),
  ].join(" ");
}

export function parseWinter(value: string | null): Winter {
  const [level, ...disabled] = value?.split(" ") ?? [];
  if (!levels.some((item) => item === level)) return preset("cozy");
  const result = preset(level as Level);
  for (const effect of effects) result[effect] = !disabled.includes("no-" + effect);
  return winterTokens(result) === value ? result : preset("cozy");
}

// Tint only the pressing. The centre label and sleeve keep their original art.
const filters = [
  "none", // Cranberry
  "hue-rotate(160deg) saturate(.72)", // Evergreen
  "sepia(.9) saturate(1.6) brightness(1.7)", // Champagne
  "grayscale(1) brightness(1.4) contrast(.48) brightness(1.6)", // Frost
  "hue-rotate(-100deg) saturate(.75) brightness(.77)", // Midnight
];

export function pressingFilter(track: { id: string; albumId?: string | null }) {
  let hash = 0;
  for (const char of track.albumId ?? track.id)
    hash = (Math.imul(hash, 31) + char.charCodeAt(0)) >>> 0;
  return filters[hash % filters.length];
}

export function recordedMinutes(
  weeks: Pick<ListeningWeek, "startDate" | "daySeconds">[],
  year: number,
) {
  let total = 0;
  for (const week of weeks) {
    const date = new Date(week.startDate + "T00:00:00Z");
    for (const seconds of week.daySeconds) {
      if (date.getUTCFullYear() === year) total += seconds;
      date.setUTCDate(date.getUTCDate() + 1);
    }
  }
  return Math.floor(total / 60);
}
