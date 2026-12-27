// SPDX-License-Identifier: AGPL-3.0-only
import { describe, expect, it } from "vitest";
import { PLAYER_EFFECTS, playerEffectsState } from "@/lib/playerEffects";

describe("playback visual preferences", () => {
  it("accepts each effect and repairs corrupt stored preferences", () => {
    for (const effect of [...PLAYER_EFFECTS, "off"]) {
      expect(playerEffectsState({ effect, intensity: 45 })).toEqual({
        effect,
        intensity: 35,
        sensitivity: 65,
      });
    }
    expect(playerEffectsState({ effect: "invalid", intensity: Number.NaN })).toEqual(
      playerEffectsState(null),
    );
    expect(playerEffectsState({ effect: "aurora", intensity: 200 }).intensity).toBe(100);
    expect(playerEffectsState({ effect: "glass", intensity: -3 }).intensity).toBe(0);
    expect(playerEffectsState({ effect: "water", intensity: 45, sensitivity: 80 })).toEqual({
      effect: "off",
      intensity: 35,
      sensitivity: 85,
    });
    expect(playerEffectsState({ effect: "ink" }).effect).toBe("off");
    expect(playerEffectsState({ effect: "fabric", sensitivity: 200 }).effect).toBe("off");
    expect(playerEffectsState({ sensitivity: -10 }).sensitivity).toBe(0);
    expect(playerEffectsState({ sensitivity: 200 }).sensitivity).toBe(100);
  });
});
