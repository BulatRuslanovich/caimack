// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { defaultRangeExtractor, useVirtualizer } from "@tanstack/react-virtual";
import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";

export function QueueViewport({
  count,
  getItemKey,
  renderRow,
  indexOf,
  activeId,
  menuId,
  initialIndex,
}: {
  count: number;
  getItemKey: (index: number) => string;
  renderRow: (index: number) => ReactNode;
  indexOf: (key: string | null) => number;
  menuId: string | null;
  activeId: string | null;
  initialIndex: number;
}) {
  const list = useRef<HTMLOListElement>(null);
  const [focused, setFocused] = useState<string | null>(null);
  const windowed = count > 150;
  const active = indexOf(activeId),
    focus = indexOf(focused),
    menu = indexOf(menuId);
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
    rangeExtractor: useCallback(
      (range) => {
        const indices = new Set(defaultRangeExtractor(range));
        if (active >= 0) indices.add(active);
        if (menu >= 0) indices.add(menu);
        if (initialIndex >= 0 && initialIndex < count) indices.add(initialIndex);
        if (focus >= 0) indices.add(focus);
        return [...indices].sort((a, b) => a - b);
      },
      [active, focus, menu, initialIndex, count],
    ),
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
