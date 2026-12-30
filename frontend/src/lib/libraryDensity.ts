// SPDX-License-Identifier: AGPL-3.0-only

import { useSyncExternalStore } from "react";
import { storedSetting } from "./storage";

export const LIBRARY_DENSITIES = ["compact", "comfortable", "spacious"] as const;
type LibraryDensity = (typeof LIBRARY_DENSITIES)[number];
const density = storedSetting("music-streaming.library-density", (value) => {
  document.documentElement.dataset.libraryDensity = parseDensity(value);
});

function parseDensity(saved: string | null): LibraryDensity {
  return saved === "compact" || saved === "spacious" ? saved : "comfortable";
}

export function setLibraryDensity(value: LibraryDensity) {
  density.write(value);
}

export function useLibraryDensity() {
  return parseDensity(useSyncExternalStore(density.subscribe, density.read, () => null));
}
