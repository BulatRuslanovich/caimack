// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { cn } from "@/lib/cn";
import { usePinnedRange } from "@/lib/usePinnedRange";
import { useVirtualizer } from "@tanstack/react-virtual";
import { useLayoutEffect, useRef, useState, type ReactNode } from "react";

export function VirtualCardGrid({
  items,
  className,
  pinned = [],
}: {
  items: ReactNode[];
  className?: string;
  pinned?: number[];
}) {
  const root = useRef<HTMLDivElement>(null);
  const [layout, setLayout] = useState({
    columns: 1,
    estimate: 240,
    gap: 24,
    margin: 0,
    measured: false,
  });
  const [focused, setFocused] = useState<number | null>(null);
  const rangeExtractor = usePinnedRange([
    ...pinned.map((index) => Math.floor(index / layout.columns)),
    focused,
  ]);
  // eslint-disable-next-line react-hooks/incompatible-library
  const virtual = useVirtualizer({
    count: Math.ceil(items.length / layout.columns),
    getScrollElement: () => document.getElementById("content"),
    initialOffset: () =>
      typeof document === "undefined" ? 0 : (document.getElementById("content")?.scrollTop ?? 0),
    estimateSize: () => layout.estimate,
    gap: layout.gap,
    scrollMargin: layout.margin,
    overscan: 3,
    initialRect: { width: 1000, height: 800 },
    rangeExtractor,
  });

  virtual.shouldAdjustScrollPositionOnItemSizeChange = layout.measured ? undefined : () => false;

  useLayoutEffect(() => {
    const element = root.current;
    const scroll = document.getElementById("content");
    if (!element || !scroll) return;
    const measure = () => {
      const css = getComputedStyle(element);
      const columns = css.gridTemplateColumns.split(" ").filter(Boolean).length;
      const gap = parseFloat(css.columnGap) || 0;
      const width = (element.clientWidth - (columns - 1) * gap) / columns;
      const margin =
        element.getBoundingClientRect().top - scroll.getBoundingClientRect().top + scroll.scrollTop;
      const rowHeight = element
        .querySelector<HTMLElement>("[data-index]")
        ?.getBoundingClientRect().height;
      const next = { columns, gap, estimate: rowHeight || width + 80, margin, measured: true };
      setLayout((previous) =>
        Object.keys(next).every(
          (key) => next[key as keyof typeof next] === previous[key as keyof typeof next],
        )
          ? previous
          : next,
      );
    };
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    observer.observe(scroll);
    measure();
    return () => observer.disconnect();
  }, []);

  return (
    <div
      ref={root}
      className={cn("library-card-grid relative", className)}
      style={{ height: virtual.getTotalSize() }}
      onFocusCapture={(event) => {
        const row = (event.target as HTMLElement).closest<HTMLElement>("[data-index]");
        if (row) setFocused(Number(row.dataset.index));
      }}
      onBlurCapture={(event) => {
        if (!event.currentTarget.contains(event.relatedTarget)) setFocused(null);
      }}
    >
      {virtual.getVirtualItems().map((row) => (
        <div
          key={row.key}
          data-index={row.index}
          ref={virtual.measureElement}
          className="absolute inset-x-0 top-0 grid"
          style={{
            transform: `translateY(${row.start - layout.margin}px)`,
            gridTemplateColumns: "inherit",
            columnGap: "inherit",
          }}
        >
          {items.slice(row.index * layout.columns, (row.index + 1) * layout.columns)}
        </div>
      ))}
    </div>
  );
}
