// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { storedSetting } from "./storage";

const details = storedSetting("music-streaming.track-details");
type Detail = "audio" | "tempo";

export function useTrackDisplay() {
  const saved = useSyncExternalStore(details.subscribe, details.read, () => null);
  const enabled = new Set((saved ?? "").split(","));
  return {
    showAudioSpec: enabled.has("audio"),
    showTempoKey: enabled.has("tempo"),
    toggle(detail: Detail) {
      // Read at the time of the action so another tab's choices are preserved.
      const next = new Set((details.read() ?? "").split(","));
      if (next.has(detail)) next.delete(detail);
      else next.add(detail);
      details.write((["audio", "tempo"] as const).filter((item) => next.has(item)).join(","));
    },
  };
}
