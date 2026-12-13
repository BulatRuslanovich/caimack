// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import * as DialogPrimitive from "@radix-ui/react-dialog";
import { useQuery } from "@tanstack/react-query";
import {
  ChevronLeftIcon,
  ChevronRightIcon,
  PauseIcon,
  PlayIcon,
  RotateCcwIcon,
  XIcon,
} from "lucide-react";
import Image from "next/image";
import { useRouter } from "next/navigation";
import { useEffect, useRef, useState, type PointerEvent, type ReactNode } from "react";
import { queries } from "@/lib/queries";
import { busiestDay, capitalize, dominantDaypart, monthName } from "@/lib/recap";
import type { Recap } from "@/lib/types";
import { useI18n, useT } from "@/contexts/I18nContext";
import { Loading } from "@/components/Loading";
import {
  BusiestDay,
  Discoveries,
  Hours,
  Intro,
  OnRepeat,
  Sound,
  Summary,
  Time,
  TopArtist,
  TopTrack,
} from "@/components/recap/slides";

const HOLD_MS = 250;
const interactive = "button, a, input, select, textarea, [contenteditable='true']";

interface Slide {
  key: string;
  label: string;
  seconds?: number;
  body: ReactNode;
}

export default function RecapPage() {
  const router = useRouter();
  const recap = useQuery(queries.recap());
  const missing = recap.isError || recap.data === null;

  useEffect(() => {
    if (missing && !recap.data) router.replace("/");
  }, [missing, recap.data, router]);

  if (recap.data) {
    return (
      <Story
        key={`${recap.data.year}-${recap.data.month}`}
        recap={recap.data}
        onClose={() => router.push("/")}
      />
    );
  }

  return (
    <div className="recap-stage grid place-items-center">
      <Loading />
    </div>
  );
}

function Story({ recap, onClose }: { recap: Recap; onClose: () => void }) {
  const { locale, t } = useI18n();
  const month = capitalize(monthName(recap.year, recap.month, locale));
  const [repeatId] = useState(
    () => recap.topTracks.find(({ track, plays }) => !track.isFavorite && plays >= 3)?.track.id,
  );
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
    setEngaged(false);
    setHeld(false);
    press.current = null;
    setIndex(position);
  };
  const slides = useSlides(recap, month, repeatId);
  const last = slides.length - 1;
  const current = Math.min(index, last);
  const slide = slides[current];
  const running = current < last && autoplay && !held && !hidden && !engaged;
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
          className="recap-stage"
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
          <DialogPrimitive.Title className="sr-only">{t("recap.title")}</DialogPrimitive.Title>
          <div className="recap-layout">
            <aside className="recap-index" aria-label={t("recap.chapters")}>
              <div className="recap-index-heading">
                <Image src="/logo-mark.svg" alt="Caimack" width={26} height={26} />
                <span>{t("recap.title")}</span>
              </div>
              <p className="recap-index-date">
                {month} <span>{recap.year}</span>
              </p>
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

            <div className="recap-poster" data-scene={slide.key}>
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
                  <span>{t("recap.title")}</span>
                  <div>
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
                onFocus={() => setEngaged(true)}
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
          </div>
        </DialogPrimitive.Content>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}

function useSlides(recap: Recap, month: string, repeatId: string | undefined): Slide[] {
  const t = useT();
  const peak = busiestDay(recap.daySeconds);
  const hours = dominantDaypart(recap.hourSeconds);
  const repeat = recap.topTracks.find(({ track }) => track.id === repeatId);
  const slides: Slide[] = [
    {
      key: "intro",
      label: t("recap.chapter.intro"),
      seconds: 7,
      body: <Intro recap={recap} month={month} />,
    },
    { key: "time", label: t("recap.chapter.time"), body: <Time recap={recap} /> },
  ];

  if (recap.topArtists.length)
    slides.push({
      key: "artist",
      label: t("recap.artist.eyebrow"),
      seconds: 12,
      body: <TopArtist recap={recap} />,
    });
  if (recap.topTracks.length)
    slides.push({
      key: "track",
      label: t("recap.track.eyebrow"),
      seconds: 12,
      body: <TopTrack recap={recap} />,
    });
  if (repeat)
    slides.push({ key: "repeat", label: t("recap.repeat.title"), body: <OnRepeat {...repeat} /> });
  if (peak)
    slides.push({
      key: "day",
      label: t("recap.day.eyebrow"),
      body: <BusiestDay recap={recap} peak={peak} />,
    });
  if (hours)
    slides.push({
      key: "hours",
      label: t("recap.hours.eyebrow"),
      body: <Hours hourSeconds={recap.hourSeconds} {...hours} />,
    });
  if (recap.soundOfMonth)
    slides.push({
      key: "sound",
      label: t("recap.sound.eyebrow"),
      body: <Sound track={recap.soundOfMonth} />,
    });
  if (recap.newArtists != null)
    slides.push({
      key: "discoveries",
      label: t("recap.discoveries.eyebrow"),
      body: <Discoveries count={recap.newArtists} picks={recap.newArtistPicks} />,
    });

  slides.push({
    key: "summary",
    label: t("recap.chapter.summary"),
    body: <Summary recap={recap} month={month} />,
  });
  return slides;
}
