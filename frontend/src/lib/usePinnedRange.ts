// SPDX-License-Identifier: AGPL-3.0-only

import { defaultRangeExtractor, type Range } from "@tanstack/react-virtual";
import { useMemo } from "react";

// Keep focused, dragged or active rows mounted even outside the visible range.
export function usePinnedRange(rows: (number | null)[]) {
  const key = rows.filter((row) => row !== null && row >= 0).join(",");
  return useMemo(() => {
    if (!key) return defaultRangeExtractor;
    const pinned = key.split(",").map(Number);
    return (range: Range) => {
      const indices = new Set(defaultRangeExtractor(range));
      for (const index of pinned) {
        if (index < range.count) indices.add(index);
      }
      return [...indices].sort((a, b) => a - b);
    };
  }, [key]);
}
