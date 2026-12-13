// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useSyncExternalStore } from "react";
import { readStored, writeStored } from "@/lib/storage";

const KEY = "music-streaming.auto-quality";
const listeners = new Set<() => void>();
export function autoQualityEnabled(): boolean {
  return readStored(KEY) !== "off";
}
function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  const onStorage = (event: StorageEvent) => {
    if (event.key === KEY || event.key === null) listener();
  };
  window.addEventListener("storage", onStorage);
  return () => {
    listeners.delete(listener);
    window.removeEventListener("storage", onStorage);
  };
}
export function setAutoQuality(enabled: boolean): void {
  writeStored(KEY, enabled ? "on" : "off");
  for (const listener of listeners) listener();
}
export function useAutoQuality(): boolean {
  return useSyncExternalStore(subscribe, autoQualityEnabled, () => true);
}
