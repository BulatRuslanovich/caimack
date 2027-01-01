// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useLayoutEffect, useRef } from "react";
import { isDesktop } from "@/desktop/runtime";

interface ScrollPosition {
  top: number;
  link?: { href: string; index: number; offset: number; left: number };
}

// Home shelves use content-visibility:auto. Their estimated heights can change
// on a return visit, so keep the clicked card at the same viewport offset.
function homeLinks(main: HTMLElement, href: string) {
  return Array.from(main.querySelectorAll<HTMLAnchorElement>(".home-page a[href]")).filter(
    (link) => link.href === href,
  );
}

// Next scrolls the first page element into view. Our scrollport is instead the
// persistent main element, whose padding must remain visible on a new page.
export function useContentScroll(pathname: string | null) {
  const content = useRef<HTMLElement>(null);
  const positions = useRef(new WeakMap<NavigationHistoryEntry, ScrollPosition>());
  const lastHome = useRef<ScrollPosition>({ top: 0 });

  useLayoutEffect(() => {
    const main = content.current;
    if (!main || !pathname || isDesktop) return;

    const entry = window.navigation?.currentEntry;
    const home = pathname === "/";
    const saved = (entry && positions.current.get(entry)) ?? (home ? lastHome.current : { top: 0 });
    const position: ScrollPosition = { top: saved.top };
    if (entry) positions.current.set(entry, position);
    if (home) lastHome.current = position;

    const captureLink = (event: MouseEvent) => {
      if (
        event.ctrlKey ||
        event.metaKey ||
        event.shiftKey ||
        event.altKey ||
        !(event.target instanceof Element)
      )
        return;
      const link = event.target.closest<HTMLAnchorElement>(".home-page a[href]");
      if (!link || !main.scrollTop) return;
      position.top = main.scrollTop;
      position.link = {
        href: link.href,
        index: homeLinks(main, link.href).indexOf(link),
        offset: link.getBoundingClientRect().top - main.getBoundingClientRect().top,
        left: link.closest(".library-card-shelf")?.scrollLeft ?? 0,
      };
    };

    const waiting = new AbortController();
    const finish = () => waiting.abort();
    const restore = () => {
      if (waiting.signal.aborted) return;
      let top = saved.top;
      if (saved.link) {
        const { href, index, left, offset } = saved.link;
        const card = homeLinks(main, href)[index];
        if (card) {
          card.closest(".library-card-shelf")?.scrollTo({ left, behavior: "instant" });
          top =
            main.scrollTop +
            card.getBoundingClientRect().top -
            main.getBoundingClientRect().top -
            offset;
        }
      }
      main.scrollTo({ top, behavior: "instant" });
      if (main.scrollTop >= top - 1) finish();
    };
    if (location.hash) finish();
    else restore();

    // The loading placeholder may be shorter than the saved offset.
    const page = main.querySelector(".app-content");
    if (!waiting.signal.aborted && page) {
      const observer = new ResizeObserver(restore);
      observer.observe(page);
      waiting.signal.addEventListener("abort", () => observer.disconnect());
      for (const event of ["wheel", "pointerdown", "keydown"])
        main.addEventListener(event, finish, { passive: true, signal: waiting.signal });
    }
    const remember = () => {
      if (waiting.signal.aborted) position.top = main.scrollTop;
    };
    if (home) main.addEventListener("click", captureLink, true);
    main.addEventListener("scroll", remember);
    return () => {
      finish();
      main.removeEventListener("click", captureLink, true);
      main.removeEventListener("scroll", remember);
    };
  }, [pathname]);

  return content;
}

export function scrollContentToTop(): void {
  const content = document.querySelector<HTMLElement>("main");
  (content ?? document.scrollingElement ?? document.documentElement).scrollTo({ top: 0 });
}

export function smoothUnlessReduced(): ScrollBehavior {
  return window.matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth";
}
