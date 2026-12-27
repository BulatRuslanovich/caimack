// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import Link from "next/link";
import { useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState, type ComponentProps } from "react";
import type { Route } from "next";
import type { UrlObject } from "url";
import { prefetchRouteData } from "@/lib/queries";
import { isDesktop } from "@/desktop/runtime";

/** Warm both the route code and its query data on intent, never every link in a list. */
export function PrefetchLink<T extends string>({
  trackCount,
  cachedPage,
  onPointerLeave,
  onBlur,
  onTouchEnd,
  onTouchCancel,
  onPointerEnter,
  onFocus,
  onTouchStart,
  onClick,
  ...props
}: Omit<ComponentProps<typeof Link>, "href"> & {
  href: Route<T> | UrlObject;
  trackCount?: number;
  cachedPage?: boolean;
}) {
  const [intent, setIntent] = useState(false);
  const client = useQueryClient();
  const timer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const cancel = () => {
    if (timer.current !== null) clearTimeout(timer.current);
    timer.current = null;
  };
  useEffect(() => cancel, [props.href, trackCount]);
  const warm = () => {
    if (
      typeof props.href !== "string" ||
      !props.href.startsWith("/") ||
      props.href.startsWith("//")
    )
      return;
    // `true` asks Next for the complete page. router.prefetch() defaults to a
    // partial loading boundary, which still makes the click wait for Flight.
    setIntent(true);
    const href = props.href;
    if (!/^\/(albums|artists|playlists)\//.test(href)) {
      void prefetchRouteData(client, href);
      return;
    }
    cancel();
    timer.current = setTimeout(() => void prefetchRouteData(client, href, trackCount), 200);
  };
  return (
    <Link
      {...props}
      prefetch={intent}
      onPointerLeave={(event) => {
        cancel();
        onPointerLeave?.(event);
      }}
      onTouchCancel={(event) => {
        cancel();
        onTouchCancel?.(event);
      }}
      onTouchEnd={(event) => {
        cancel();
        onTouchEnd?.(event);
      }}
      onBlur={(event) => {
        cancel();
        onBlur?.(event);
      }}
      onClick={(event) => {
        cancel();
        onClick?.(event);
        if (
          !event.defaultPrevented &&
          !isDesktop &&
          !navigator.onLine &&
          typeof props.href === "string" &&
          (cachedPage ||
            isAudiobookPath(event.currentTarget.pathname) ||
            (isAudiobookPath(location.pathname) && props.href === "/")) &&
          event.button === 0 &&
          !event.metaKey &&
          !event.ctrlKey &&
          !event.altKey &&
          !event.shiftKey
        ) {
          event.preventDefault();
          location.assign(event.currentTarget.href);
        }
      }}
      onPointerEnter={(event) => {
        warm();
        onPointerEnter?.(event);
      }}
      onFocus={(event) => {
        warm();
        onFocus?.(event);
      }}
      onTouchStart={(event) => {
        warm();
        onTouchStart?.(event);
      }}
    />
  );
}

function isAudiobookPath(path: string) {
  return path === "/audiobooks" || path.startsWith("/audiobooks/");
}
