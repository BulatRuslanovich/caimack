// SPDX-License-Identifier: AGPL-3.0-only
import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { translateWith, type TranslationKey, type TranslationValues } from "@/lib/i18n";
import { ru } from "@/lib/i18n/ru";
import { PlayerTransport } from "./PlayerTransport";

const state = vi.hoisted(() => ({
  isPlaying: false,
  buffering: false,
  shuffle: false,
  repeat: "off",
}));
vi.mock("@/contexts/PlayerContext", () => ({
  usePlayerState: () => state,
  usePlayerActions: () => ({
    toggle: vi.fn(),
    next: vi.fn(),
    previous: vi.fn(),
    toggleShuffle: vi.fn(),
    cycleRepeat: vi.fn(),
  }),
}));
vi.mock("@/contexts/I18nContext", () => ({
  useT: () => (key: TranslationKey, values?: TranslationValues) =>
    translateWith(ru, "ru", key, values),
}));

function pressed(markup: string, label: string) {
  const button = markup
    .match(/<button\b[^>]*>/g)
    ?.find((tag) => tag.includes(`aria-label="${label}"`));
  return button?.match(/aria-pressed="(true|false)"/)?.[1];
}

describe("persistent playback modes", () => {
  it.each([
    ["off", "player.repeatOff", true],
    ["all", "player.repeatAll", false],
    ["one", "player.repeatOne", true],
  ] as const)("exposes repeat=%s independently of shuffle", (repeat, key, shuffle) => {
    Object.assign(state, { shuffle, repeat });
    const markup = renderToStaticMarkup(<PlayerTransport />);
    const label = translateWith(ru, "ru", "player.repeat", { mode: ru[key] });
    expect(pressed(markup, ru["player.shuffle"])).toBe(String(shuffle));
    expect(pressed(markup, label)).toBe(String(repeat !== "off"));
  });
});
