// SPDX-License-Identifier: AGPL-3.0-only

import { useSyncExternalStore } from "react";
import { storedSetting } from "@/lib/storage";

const visualizer = storedSetting("music-streaming.visualizer");

export function setVisualizer(on: boolean): void {
  visualizer.write(on ? "on" : "off");
}

export function useVisualizer(): boolean {
  return useSyncExternalStore(
    visualizer.subscribe,
    () => visualizer.read() !== "off",
    () => false,
  );
}
