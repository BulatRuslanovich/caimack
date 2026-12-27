// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { storedSetting } from "@/lib/storage";

const remaining = storedSetting("music-streaming.remaining");

export function toggleRemainingTime() {
  remaining.write(remaining.read() === "1" ? "0" : "1");
}

export function useRemainingTime(): boolean {
  return useSyncExternalStore(
    remaining.subscribe,
    () => remaining.read() === "1",
    () => false,
  );
}
