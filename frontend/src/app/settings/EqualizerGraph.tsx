// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useEffect, useId, useRef, useState } from "react";
import { Minus, Plus } from "lucide-react";
import { useI18n } from "@/contexts/I18nContext";
import { usePlayerState } from "@/contexts/PlayerContext";
import { trackCoverUrl } from "@/lib/media";
import { useCoverTone } from "@/lib/useCoverTone";
import { useCoverToneEnabled } from "@/lib/theme";
import {
  EQ_BANDS,
  EQ_LIMIT_DB,
  EQ_STEP_DB,
  watchSpectrum,
  type useEqualizer,
} from "@/lib/playback/equalizer";
import { frequencyAt } from "@/lib/playback/equalizer-response";
import { cn } from "@/lib/cn";

const MIN_DB = -EQ_LIMIT_DB;
const SPECTRUM_COLUMNS = 80;
const edges = Array.from({ length: SPECTRUM_COLUMNS + 1 }, (_, i) =>
  frequencyAt((i * EQ_BANDS.length) / SPECTRUM_COLUMNS - 0.5),
);

function Spectrum({ after }: { after: boolean }) {
  const ref = useRef<SVGPathElement>(null);
  useEffect(() => {
    const path = ref.current;
    if (!path) return;
    const motion = window.matchMedia("(prefers-reduced-motion: reduce)");
    let visible = false;
    let frame = 0;
    let last = -Infinity;
    let watch: ReturnType<typeof watchSpectrum> = null;
    const bins = new Float32Array(2048);
    const count = SPECTRUM_COLUMNS;
    const tick = (now: number) => {
      frame = requestAnimationFrame(tick);
      if (now - last < (watch ? 1000 / 30 : 250)) return;
      last = now;
      watch ??= watchSpectrum(after);
      if (!watch) return;
      const { node } = watch;
      node.getFloatFrequencyData(bins);
      const binHz = node.context.sampleRate / node.fftSize;
      let d = "M0 100";
      for (let i = 0; i < count; i++) {
        const start = Math.max(1, Math.round(edges[i] / binHz));
        const end = Math.min(bins.length, Math.max(start + 1, Math.round(edges[i + 1] / binHz)));
        let db = -90;
        for (let j = start; j < end; j++) db = Math.max(db, bins[j]);
        d +=
          " L" + ((i + 0.5) * 100) / count + " " + (100 - Math.min(96, (db + 90) * 1.1)).toFixed(1);
      }
      path.setAttribute("d", d + " L100 100 Z");
    };
    const stop = () => {
      cancelAnimationFrame(frame);
      watch?.release();
      watch = null;
      path.removeAttribute("d");
    };
    const sync = () => {
      stop();
      if (visible && !document.hidden && !motion.matches) frame = requestAnimationFrame(tick);
    };
    const observer = new IntersectionObserver(([entry]) => {
      visible = entry.isIntersecting;
      sync();
    });
    observer.observe(path.ownerSVGElement!);
    motion.addEventListener("change", sync);
    document.addEventListener("visibilitychange", sync);
    return () => {
      stop();
      observer.disconnect();
      motion.removeEventListener("change", sync);
      document.removeEventListener("visibilitychange", sync);
    };
  }, [after]);
  return <path ref={ref} fill="currentColor" opacity={0.28} />;
}

type Mode = "off" | "before" | "after";

export function EqualizerGraph({
  eq,
  decibels,
  local,
}: {
  eq: ReturnType<typeof useEqualizer>;
  decibels: (gain: number) => string;
  local: boolean;
}) {
  const { t, locale } = useI18n();
  const { currentTrack, isPlaying } = usePlayerState();
  const cover = useCoverToneEnabled();
  const tone = useCoverTone(
    cover && currentTrack && local ? trackCoverUrl(currentTrack, "thumb") : null,
    "player",
  );
  const fill = useId();
  const [mode, setMode] = useState<Mode>("after");
  const [selected, select] = useState(5);
  const [dragging, setDragging] = useState(false);
  const start = useRef({ y: 0, gain: 0, scale: 0 });
  const frequency = (hz: number) =>
    hz < 1000
      ? t("settings.equalizerHz", { value: hz })
      : t("settings.equalizerKhz", { value: (hz / 1000).toLocaleString(locale) });
  const { curve } = eq.response;
  const range = Math.max(EQ_LIMIT_DB, Math.ceil(Math.max(...curve.map(Math.abs)) / 3 - 1e-8) * 3);
  const y = (gain: number) => 50 - (gain * 50) / range;
  const x = (i: number) => ((i + 0.5) * 100) / EQ_BANDS.length;
  const line = curve
    .map(
      (gain, i) =>
        (i ? "L" : "M") + ((100 * i) / (curve.length - 1)).toFixed(2) + " " + y(gain).toFixed(2),
    )
    .join(" ");
  const delta = (amount: number) => eq.setGain(selected, eq.gains[selected] + amount);
  const labels = {
    off: t("settings.equalizerOff"),
    before: t("settings.equalizerBefore"),
    after: t("settings.equalizerAfter"),
  };
  const transition = dragging
    ? ""
    : "motion-safe:transition-[d,top,color] motion-safe:duration-200";
  return (
    <div className="min-w-0">
      {local && (
        <div className="mb-3 flex flex-wrap items-center justify-between gap-2 motion-reduce:hidden">
          <span className="text-sm text-muted-foreground">{t("settings.equalizerSpectrum")}</span>
          <div
            className="flex rounded-lg bg-muted p-0.5 text-xs"
            role="group"
            aria-label={t("settings.equalizerSpectrum")}
          >
            {(["before", "after", "off"] as const).map((key) => (
              <button
                type="button"
                key={key}
                aria-pressed={mode === key}
                className={cn(
                  "min-h-9 rounded-md px-3 font-medium",
                  mode === key
                    ? "bg-background text-foreground shadow-sm"
                    : "text-muted-foreground",
                )}
                onClick={() => setMode(key)}
              >
                {labels[key]}
              </button>
            ))}
          </div>
        </div>
      )}
      <div className="ml-6">
        <div
          aria-hidden="true"
          className="mt-4 hidden grid-cols-10 text-center text-xs text-muted-foreground tabular-nums sm:grid"
        >
          {eq.gains.map((gain, i) => (
            <span key={EQ_BANDS[i]} className={selected === i ? "text-foreground" : ""}>
              {decibels(gain)}
            </span>
          ))}
        </div>
        <div
          className="relative mt-5 mb-4 h-56 select-none text-primary motion-safe:transition-colors motion-safe:duration-500"
          style={
            tone
              ? {
                  color: `color-mix(in oklab, oklch(65% ${Math.min(0.22, tone.chroma * 1.5)} ${tone.hue}) 72%, var(--foreground))`,
                }
              : undefined
          }
        >
          {[range, range / 2, 0, -range / 2, -range].map((tick) => (
            <span
              key={tick}
              aria-hidden="true"
              className="absolute right-full mr-1 -translate-y-1/2 text-[10px] text-muted-foreground tabular-nums"
              style={{ top: y(tick) + "%" }}
            >
              {tick > 0 ? "+" : ""}
              {tick.toLocaleString(locale)}
            </span>
          ))}
          <svg
            viewBox="0 0 100 100"
            preserveAspectRatio="none"
            aria-hidden="true"
            className="absolute inset-0 size-full overflow-visible"
          >
            <defs>
              <linearGradient id={fill} x1="0" x2="0" y1="0" y2="1">
                <stop offset="0%" stopColor="currentColor" stopOpacity={0.24} />
                <stop offset="100%" stopColor="currentColor" stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <rect x={selected * 10} width="10" height="100" fill="currentColor" opacity={0.08} />
            {[-range, -range / 2, 0, range / 2, range].map((tick) => (
              <line
                key={tick}
                x1={0}
                x2={100}
                y1={y(tick)}
                y2={y(tick)}
                stroke="var(--border)"
                strokeDasharray={tick ? "3 3" : undefined}
                vectorEffect="non-scaling-stroke"
              />
            ))}
            {EQ_BANDS.map((hz, i) => (
              <line
                key={hz}
                x1={x(i)}
                x2={x(i)}
                y1={0}
                y2={100}
                stroke="var(--border)"
                vectorEffect="non-scaling-stroke"
              />
            ))}
            {local && isPlaying && mode !== "off" && <Spectrum after={mode === "after"} />}
            <path
              d={line + " L100 100 L0 100 Z"}
              fill={"url(#" + fill + ")"}
              className={transition}
            />
            <path
              d={line}
              fill="none"
              stroke="currentColor"
              strokeWidth="2"
              vectorEffect="non-scaling-stroke"
              className={transition}
            />
          </svg>
          {EQ_BANDS.map((hz, i) => (
            <div
              key={hz}
              role="slider"
              tabIndex={0}
              aria-orientation="vertical"
              aria-label={t("settings.equalizerBand", { band: frequency(hz) })}
              aria-valuemin={MIN_DB}
              aria-valuemax={EQ_LIMIT_DB}
              aria-valuenow={eq.gains[i]}
              aria-valuetext={decibels(eq.gains[i])}
              onFocus={() => select(i)}
              onDoubleClick={() => eq.setGain(i, 0)}
              onPointerDown={(event) => {
                if (!event.isPrimary || event.button !== 0) return;
                select(i);
                const rect = event.currentTarget.getBoundingClientRect();
                const onHandle =
                  Math.abs(event.clientY - rect.top - (y(eq.gains[i]) * rect.height) / 100) <= 24;
                if (!onHandle && event.pointerType !== "mouse") return;
                event.currentTarget.setPointerCapture(event.pointerId);
                setDragging(true);
                const gain = onHandle
                  ? eq.gains[i]
                  : range * (1 - (2 * (event.clientY - rect.top)) / rect.height);
                start.current = { gain, y: event.clientY, scale: (2 * range) / rect.height };
                if (!onHandle) eq.setGain(i, gain);
              }}
              onPointerMove={(event) => {
                if (
                  event.isPrimary &&
                  event.currentTarget.hasPointerCapture(event.pointerId) &&
                  dragging
                ) {
                  const origin = start.current;
                  eq.setGain(i, origin.gain + (origin.y - event.clientY) * origin.scale);
                }
              }}
              onLostPointerCapture={() => setDragging(false)}
              onKeyDown={(event) => {
                const gain = eq.gains[i];
                const values: Record<string, number> = {
                  Home: -EQ_LIMIT_DB,
                  End: EQ_LIMIT_DB,
                  ArrowUp: gain + EQ_STEP_DB,
                  ArrowRight: gain + EQ_STEP_DB,
                  ArrowDown: gain - EQ_STEP_DB,
                  ArrowLeft: gain - EQ_STEP_DB,
                  PageUp: gain + 3,
                  PageDown: gain - 3,
                  "0": 0,
                };
                if (Object.hasOwn(values, event.key)) {
                  event.preventDefault();
                  eq.setGain(i, values[event.key]);
                }
              }}
              className="group absolute inset-y-0 w-[10%] cursor-ns-resize outline-none"
              style={{ left: i * 10 + "%" }}
            >
              <span
                className={cn(
                  "absolute left-0 grid h-12 w-full -translate-y-1/2 touch-none place-items-center",
                  transition,
                )}
                style={{ top: y(eq.gains[i]) + "%" }}
              >
                <span
                  className={cn(
                    "size-3 rounded-full border-2 border-background bg-current group-focus-visible:ring-2 group-focus-visible:ring-ring group-focus-visible:ring-offset-2",
                    selected === i && "size-4 ring-2 ring-current",
                  )}
                />
                {dragging && selected === i && (
                  <span
                    className="pointer-events-none absolute bottom-10 z-10 rounded-md bg-foreground px-2 py-1 text-xs whitespace-nowrap text-background shadow-sm"
                    style={{ left: i < 3 ? 0 : undefined, right: i > 6 ? 0 : undefined }}
                  >
                    {frequency(hz)} · {decibels(eq.gains[i])}
                  </span>
                )}
              </span>
            </div>
          ))}
        </div>
        <div
          aria-hidden="true"
          className="grid grid-cols-10 text-center text-[10px] text-muted-foreground tabular-nums sm:text-xs"
        >
          {EQ_BANDS.map((hz, i) => (
            <span key={hz} className={selected === i ? "font-bold text-foreground" : ""}>
              {hz < 1000 ? hz : hz / 1000 + "k"}
            </span>
          ))}
        </div>
      </div>
      <div className="mt-4 flex items-center justify-between gap-1">
        <span className="font-medium tabular-nums">{frequency(EQ_BANDS[selected])}</span>
        <div className="flex items-center rounded-lg border border-border">
          <button
            type="button"
            aria-label={t("settings.equalizerLess")}
            className="grid size-11 place-items-center"
            disabled={eq.gains[selected] <= -EQ_LIMIT_DB}
            onClick={() => delta(-EQ_STEP_DB)}
          >
            <Minus size={16} />
          </button>
          <button
            type="button"
            title={t("settings.equalizerZero")}
            aria-label={t("settings.equalizerZero") + " · " + decibels(eq.gains[selected])}
            onClick={() => eq.setGain(selected, 0)}
            className="min-h-11 min-w-20 text-sm font-medium text-primary tabular-nums"
          >
            {decibels(eq.gains[selected])}
          </button>
          <button
            type="button"
            aria-label={t("settings.equalizerMore")}
            className="grid size-11 place-items-center"
            disabled={eq.gains[selected] >= EQ_LIMIT_DB}
            onClick={() => delta(EQ_STEP_DB)}
          >
            <Plus size={16} />
          </button>
        </div>
      </div>
    </div>
  );
}
