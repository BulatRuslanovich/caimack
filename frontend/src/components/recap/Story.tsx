// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import * as DialogPrimitive from "@radix-ui/react-dialog";
import {
  ChevronLeftIcon,
  ChevronRightIcon,
  PauseIcon,
  PlayIcon,
  RotateCcwIcon,
  XIcon,
} from "lucide-react";
import Image from "next/image";
import {
  createContext,
  useEffect,
  useRef,
  useState,
  type PointerEvent,
  type ReactNode,
} from "react";
import { useT } from "@/contexts/I18nContext";
import type { Track } from "@/lib/types";

export const StoryPlaying = createContext(true);

const HOLD_MS = 250;
const interactive = "button, a, input, select, textarea, [contenteditable='true']";

export interface Slide {
  key: string;
  label: string;
  seconds?: number;
  body: ReactNode;
  preview?: Track;
  wait?: boolean;
}

interface StoryProps {
  title: string;
  date: ReactNode;
  slides: Slide[];
  onClose: () => void;
  onReplay?: () => void;
  className?: string;
  controls?: (slide: Slide) => ReactNode;
  backdrop?: (slide: Slide) => ReactNode;
}

export function Story({
  title,
  date,
  slides,
  onClose,
  onReplay,
  className = "",
  controls,
  backdrop,
}: StoryProps) {
  const t = useT();
  const [index, setIndex] = useState(0);
  const [autoplay, setAutoplay] = useState(false);
  const [hidden, setHidden] = useState(false);
  const [engaged, setEngaged] = useState(false);
  const [held, setHeld] = useState(false);
  const dialog = useRef<HTMLDivElement>(null);
  const press = useRef<{ id: number; x: number; y: number; time: number } | null>(null);

  useEffect(() => {
    const motion = window.matchMedia("(prefers-reduced-motion: reduce)");
    const updateMotion = () => setAutoplay(!motion.matches);
    const updateVisibility = () => setHidden(document.hidden);
    updateMotion();
    updateVisibility();
    motion.addEventListener("change", updateMotion);
    document.addEventListener("visibilitychange", updateVisibility);
    return () => {
      motion.removeEventListener("change", updateMotion);
      document.removeEventListener("visibilitychange", updateVisibility);
    };
  }, []);

  const select = (position: number) => {
    if (document.activeElement?.closest(".recap-slide-scroll")) dialog.current?.focus();
    setEngaged(false);
    setHeld(false);
    press.current = null;
    setIndex(position);
  };
  const last = slides.length - 1;
  const current = Math.min(index, last);
  const slide = slides[current];
  const playing = autoplay && !held && !hidden;
  const running = current < last && playing && !engaged && !slide.wait;
  const go = (step: number) => select(Math.max(0, Math.min(current + step, last)));
  const count = t("recap.position", { current: current + 1, total: slides.length });

  function startPress(event: PointerEvent<HTMLDivElement>) {
    if (!event.isPrimary || event.button !== 0 || (event.target as Element).closest(interactive))
      return;
    press.current = {
      id: event.pointerId,
      x: event.clientX,
      y: event.clientY,
      time: event.timeStamp,
    };
    setHeld(true);
  }

  function cancelPress() {
    press.current = null;
    setHeld(false);
  }

  function endPress(event: PointerEvent<HTMLDivElement>) {
    const start = press.current;
    if (!start || start.id !== event.pointerId) return;
    cancelPress();
    if (event.pointerType === "mouse") return;

    const x = event.clientX - start.x;
    const y = event.clientY - start.y;
    if (Math.abs(x) > 48 && Math.abs(x) > Math.abs(y) * 1.4) {
      go(x < 0 ? 1 : -1);
    } else if (Math.abs(x) < 12 && Math.abs(y) < 12 && event.timeStamp - start.time < HOLD_MS) {
      const bounds = event.currentTarget.getBoundingClientRect();
      const position = (event.clientX - bounds.left) / bounds.width;
      if (position < 0.22) go(-1);
      if (position > 0.78) go(1);
    }
  }

  return (
    <DialogPrimitive.Root open onOpenChange={(open) => !open && onClose()}>
      <DialogPrimitive.Portal>
        <DialogPrimitive.Content
          ref={dialog}
          className={`recap-stage ${className}`}
          onOpenAutoFocus={(event) => {
            event.preventDefault();
            dialog.current?.focus();
          }}
          aria-describedby={undefined}
          onKeyDown={(event) => {
            if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
            if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
              event.preventDefault();
              go(event.key === "ArrowLeft" ? -1 : 1);
            } else if (event.key === " " && !(event.target as Element).closest(interactive)) {
              event.preventDefault();
              setAutoplay((value) => !value);
            }
          }}
        >
          <DialogPrimitive.Title className="sr-only">{title}</DialogPrimitive.Title>
          <div className="recap-layout">
            <aside className="recap-index" aria-label={t("recap.chapters")}>
              <div className="recap-index-heading">
                <Image src="/logo-mark.svg" alt="Caimack" width={26} height={26} />
                <span>{title}</span>
              </div>
              <p className="recap-index-date">{date}</p>
              <ol>
                {slides.map(({ key, label }, position) => (
                  <li key={key}>
                    <button
                      type="button"
                      aria-current={position === current ? "step" : undefined}
                      onClick={() => select(position)}
                    >
                      <span>{String(position + 1).padStart(2, "0")}</span>
                      {label}
                    </button>
                  </li>
                ))}
              </ol>
            </aside>

            <StoryPlaying.Provider value={playing}>
              <div
                className="recap-poster"
                data-scene={slide.key}
                data-paused={!playing || undefined}
              >
                {backdrop?.(slide)}
                <header className="recap-poster-header">
                  <div className="recap-segments" aria-hidden="true">
                    {slides.map(({ key }, position) => (
                      <span key={key}>
                        {position < current || (position === last && current === last) ? (
                          <i />
                        ) : position === current ? (
                          <i
                            className="recap-progress"
                            style={{
                              animationDuration: `${slide.seconds ?? 9}s`,
                              animationPlayState: running ? "running" : "paused",
                            }}
                            onAnimationEnd={() => {
                              if (running) go(1);
                            }}
                          />
                        ) : null}
                      </span>
                    ))}
                  </div>
                  <div className="recap-header-row">
                    <span>{title}</span>
                    <div>
                      {controls?.(slide)}
                      <button
                        type="button"
                        className="recap-icon"
                        aria-label={autoplay ? t("recap.pause") : t("recap.resume")}
                        onClick={() => setAutoplay((value) => !value)}
                      >
                        {autoplay ? <PauseIcon size={17} /> : <PlayIcon size={17} />}
                      </button>
                      <DialogPrimitive.Close className="recap-icon" aria-label={t("recap.close")}>
                        <XIcon size={20} />
                      </DialogPrimitive.Close>
                    </div>
                  </div>
                </header>

                <div
                  className="recap-slide-scroll"
                  key={slide.key}
                  onPointerDown={startPress}
                  onPointerUp={endPress}
                  onPointerLeave={cancelPress}
                  onPointerCancel={cancelPress}
                  onFocus={(event) => setEngaged(event.target.matches(":focus-visible"))}
                  onBlur={(event) => {
                    if (!event.currentTarget.contains(event.relatedTarget)) setEngaged(false);
                  }}
                >
                  <div className="recap-slide">{slide.body}</div>
                </div>

                <footer className="recap-poster-footer">
                  <p className="recap-position" role="status">
                    <span className="sr-only">{count}</span>
                    <span aria-hidden="true">
                      {String(current + 1).padStart(2, "0")}{" "}
                      <span>/ {String(slides.length).padStart(2, "0")}</span>
                    </span>
                  </p>
                  <div>
                    {current === last && (
                      <button
                        type="button"
                        className="recap-icon recap-arrow"
                        onClick={() => {
                          dialog.current?.focus();
                          onReplay?.();
                          select(0);
                        }}
                        aria-label={t("recap.again")}
                        title={t("recap.again")}
                      >
                        <RotateCcwIcon size={17} />
                      </button>
                    )}
                    <button
                      type="button"
                      className="recap-icon recap-arrow"
                      aria-disabled={current === 0}
                      onClick={() => go(-1)}
                      aria-label={t("recap.previous")}
                    >
                      <ChevronLeftIcon size={20} />
                    </button>
                    <button
                      type="button"
                      className="recap-icon recap-arrow"
                      aria-disabled={current === last}
                      onClick={() => go(1)}
                      aria-label={t("recap.next")}
                    >
                      <ChevronRightIcon size={20} />
                    </button>
                  </div>
                </footer>
              </div>
            </StoryPlaying.Provider>
          </div>
        </DialogPrimitive.Content>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}
