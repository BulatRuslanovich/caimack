// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useSyncExternalStore } from "react";
import { storedSetting } from "@/lib/storage";

const quality = storedSetting("music-streaming.auto-quality");

export function autoQualityEnabled(): boolean {
  return quality.read() !== "off";
}

export function setAutoQuality(enabled: boolean): void {
  quality.write(enabled ? "on" : "off");
}

export function useAutoQuality(): boolean {
  return useSyncExternalStore(quality.subscribe, autoQualityEnabled, () => true);
}
