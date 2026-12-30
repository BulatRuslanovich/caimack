// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { usePinnedRange } from "@/lib/usePinnedRange";
import { useVirtualizer } from "@tanstack/react-virtual";
import { useEffect, useRef, useState, type ReactNode, type RefObject } from "react";

export function QueueViewport({
  list,
  count,
  getItemKey,
  renderRow,
  indexOf,
  activeId,
  menuId,
  initialIndex,
}: {
  list: RefObject<HTMLOListElement | null>;
  count: number;
  getItemKey: (index: number) => string;
  renderRow: (index: number) => ReactNode;
  indexOf: (key: string | null) => number;
  menuId: string | null;
  activeId: string | null;
  initialIndex: number;
}) {
  const [focused, setFocused] = useState<string | null>(null);
  const windowed = count > 150;
  const active = indexOf(activeId),
    focus = indexOf(focused),
    menu = indexOf(menuId);
  const rangeExtractor = usePinnedRange([active, focus, menu, initialIndex]);
  // This component uses TanStack's imperative measurements; do not compiler-memoize it.
  // eslint-disable-next-line react-hooks/incompatible-library
  const virtual = useVirtualizer({
    count,
    enabled: windowed,
    getScrollElement: () => list.current,
    estimateSize: () => 72,
    getItemKey,
    overscan: 12,
    gap: 2,
    rangeExtractor,
  });
  const initial = useRef(initialIndex);
  useEffect(() => {
    if (windowed) virtual.scrollToIndex(initial.current, { align: "center" });
    else list.current?.querySelector("[data-current]")?.scrollIntoView({ block: "center" });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <ol
      ref={list}
      className="relative min-h-0 flex-1 overflow-y-auto overscroll-contain"
      onFocusCapture={(event) =>
        setFocused(
          (event.target as HTMLElement).closest<HTMLElement>("[data-entry]")?.dataset.entry ?? null,
        )
      }
      onBlurCapture={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setFocused(null);
      }}
    >
      {windowed ? (
        <>
          <li
            aria-hidden="true"
            style={{ height: virtual.getTotalSize(), pointerEvents: "none" }}
          />
          {virtual.getVirtualItems().map((row) => (
            <li
              key={row.key}
              data-entry={getItemKey(row.index)}
              data-index={row.index}
              ref={virtual.measureElement}
              className="absolute inset-x-0 top-0"
              style={{ transform: `translateY(${row.start}px)` }}
            >
              {renderRow(row.index)}
            </li>
          ))}
        </>
      ) : (
        Array.from({ length: count }, (_, index) => (
          <li key={getItemKey(index)} data-entry={getItemKey(index)} className="mb-0.5">
            {renderRow(index)}
          </li>
        ))
      )}
    </ol>
  );
}
