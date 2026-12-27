// SPDX-License-Identifier: AGPL-3.0-only

import { Volume2Icon, VolumeXIcon } from "lucide-react";
import { useContext, useEffect, useEffectEvent, useMemo, useRef, useState } from "react";
import { useI18n, useT } from "@/contexts/I18nContext";
import { usePlayerActions, usePlayerState } from "@/contexts/PlayerContext";
import { useDesktopUnavailable } from "@/desktop/api";
import { useBrowserOffline } from "@/lib/useBrowserOffline";
import { mediaUrl } from "@/lib/media";
import { capitalize, galaxyLabels, monthName, schedulePreviewGain } from "@/lib/recap";
import type { Track, YearStory } from "@/lib/types";
import { StoryPlaying } from "./Story";

// Clips do not touch the user's queue, playback position, Connect session or listening stats.
export function YearSound({
  scene,
  track,
  seconds,
  onHeard,
}: {
  scene: string;
  track?: Track;
  seconds: number;
  onHeard: (id: string) => void;
}) {
  const { isPlaying, muted, volume } = usePlayerState();
  const player = usePlayerActions();
  const playing = useContext(StoryPlaying);
  const t = useT();
  const [quiet, setQuiet] = useState(muted || isPlaying);
  const silent = quiet || isPlaying || volume === 0;
  const audio = useRef<AudioContext | null>(null);
  const preview = useRef<HTMLAudioElement | null>(null);
  const started = useRef(false);
  const rememberClip = useEffectEvent(onHeard);
  // Commit only on departure. Pausing, buffering and toggling sound stay in the same visit.
  useEffect(() => {
    const id = track?.id;
    return () => {
      if (id && started.current) rememberClip(id);
      started.current = false;
    };
  }, [scene, track?.id]);
  const unavailable = useDesktopUnavailable(track?.id ?? "");
  const browserOffline = useBrowserOffline();
  const src =
    track && !unavailable && !browserOffline
      ? mediaUrl.stream(track.id, track.mediaVersion)
      : undefined;
  const start = track
    ? Math.min(
        Math.max(0, track.durationSeconds - 16),
        Math.max(track.cues?.audioStart ?? 0, track.durationSeconds * 0.29),
      )
    : 0;

  useEffect(
    () => () => {
      void audio.current?.close();
      audio.current = null;
    },
    [],
  );

  useEffect(() => {
    if (!src || silent || typeof AudioContext === "undefined") return;
    const context = (audio.current ??= new AudioContext());
    const clip = new Audio();
    preview.current = clip;
    const source = context.createMediaElementSource(clip);
    const fade = context.createGain();
    fade.gain.value = 0;
    source.connect(fade).connect(context.destination);
    clip.preload = "none";
    clip.src = src;
    clip.currentTime = start;
    clip.onwaiting = clip.onpause = () => {
      fade.gain.cancelScheduledValues(0);
      fade.gain.value = 0;
    };
    clip.onplaying = () => {
      started.current = true;
      const duration = Number.isFinite(clip.duration)
        ? Math.min(seconds, clip.duration - start)
        : seconds;
      schedulePreviewGain(
        fade.gain,
        context.currentTime,
        Math.max(0, clip.currentTime - start),
        duration,
      );
    };
    clip.ontimeupdate = () => {
      if (clip.currentTime >= start + seconds) clip.pause();
    };
    return () => {
      preview.current = null;
      clip.onplaying = clip.onwaiting = clip.onpause = clip.ontimeupdate = null;
      clip.pause();
      source.disconnect();
      fade.disconnect();
      clip.removeAttribute("src");
      clip.load();
    };
  }, [scene, src, start, silent, seconds]);

  useEffect(() => {
    const clip = preview.current;
    if (!clip) return;
    clip.volume = volume;
    if (!playing) return clip.pause();
    if (clip.currentTime >= start + seconds || clip.ended) return;
    if (audio.current?.state === "suspended") void audio.current.resume().catch(() => {});
    void clip.play().catch((error) => {
      if (preview.current === clip && error.name !== "AbortError") setQuiet(true);
    });
  }, [scene, src, start, playing, silent, volume, seconds]);

  if (!src || typeof AudioContext === "undefined") return null;
  return (
    <button
      className="recap-icon"
      type="button"
      aria-label={t(silent ? "year.sound" : "year.silent")}
      onClick={() => {
        if (isPlaying) player.pause();
        setQuiet(!silent);
      }}
    >
      {silent ? <VolumeXIcon size={18} /> : <Volume2Icon size={18} />}
    </button>
  );
}

// Keep the elapsed time over a long press, an explicit pause and a backgrounded tab.
function useClock(duration: number, draw: (elapsed: number) => void) {
  const playing = useContext(StoryPlaying);
  const elapsed = useRef(0);
  const render = useEffectEvent(draw);
  useEffect(() => {
    let frame = 0;
    let previous = performance.now();
    const reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const tick = (now: number) => {
      if (playing && !reduce) elapsed.current += Math.max(0, (now - previous) / 1000);
      previous = now;
      render(
        reduce || (!playing && !elapsed.current) ? duration : Math.min(duration, elapsed.current),
      );
      if (playing && !reduce && elapsed.current < duration) frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(frame);
  }, [playing, duration]);
}

export function YearNumber({ value }: { value: number }) {
  const { locale } = useI18n();
  const ref = useRef<HTMLSpanElement>(null);
  useClock(2, (time) => {
    const current = Math.round(value * (1 - (1 - time / 2) ** 4));
    if (ref.current) ref.current.textContent = current.toLocaleString(locale);
  });
  return (
    <span ref={ref} aria-label={value.toLocaleString(locale)}>
      {value.toLocaleString(locale)}
    </span>
  );
}

export function activeMonths(data: YearStory) {
  const mask = data.galaxy.reduce((all, star) => all | star.months, 0);
  return Array.from({ length: 12 }, (_, i) => i).filter((i) => mask & (1 << i));
}

export function ArtistRace({ data }: { data: YearStory }) {
  const { locale, t } = useI18n();
  const months = activeMonths(data);
  const [step, setStep] = useState(0);
  useClock(10, (time) =>
    setStep(Math.min(months.length - 1, Math.floor((time * months.length) / 10))),
  );
  const month = months[step];
  const rows = data.topArtists
    .map(({ artist, monthSeconds }) => ({
      artist,
      total: monthSeconds.slice(0, month + 1).reduce((a, b) => a + b, 0),
    }))
    .sort((a, b) => b.total - a.total);

  return (
    <>
      <p className="year-label">{t(months.length > 1 ? "year.race" : "listening.artists")}</p>
      <h2 key={month}>{capitalize(monthName(data.year, month + 1, locale))}</h2>
      <div className="year-race" style={{ height: `calc(${rows.length} * var(--row, 15cqw))` }}>
        {rows.map(({ artist, total }, i) => (
          <div key={artist.id} style={{ transform: `translateY(${100 * i}%)` }}>
            <p>
              <strong>
                {i + 1} · {artist.name}
              </strong>
              {t("unit.minutes", { count: Math.round(total / 60) })}
            </p>
            <div style={{ transform: `scaleX(${total / Math.max(1, rows[0].total)})` }} />
          </div>
        ))}
      </div>
      <p>{t("year.raceNote")}</p>
    </>
  );
}

export function Galaxy({ data }: { data: YearStory }) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const { t, locale } = useI18n();
  const anchors = useMemo(() => galaxyLabels(data.galaxy), [data.galaxy]);
  const months = activeMonths(data);
  const [month, setMonth] = useState(months[0]);
  const max = data.galaxy[0].plays;
  useClock(15, (time) => {
    const node = canvas.current;
    const ctx = node?.getContext("2d");
    if (!node || !ctx) return;
    const progress = Math.min(1, time / 12);
    const current = months[Math.min(months.length - 1, Math.floor(progress * months.length))];
    if (month !== current) setMonth(current);
    const spin = time * 0.24;
    const c = Math.cos(spin);
    const s = Math.sin(spin);
    const tilt = 0.44 * Math.sin(time * 0.57);
    const up = Math.cos(tilt);
    const forward = Math.sin(tilt);
    const depth = 1 - 0.55 * Math.exp(-time * 1.5);
    ctx.clearRect(0, 0, 800, 800);
    const artists = new Map<string, [number, number]>();
    const labels: { name: string; x: number; y: number; halfWidth: number }[] = [];
    const fontSize = 26;
    ctx.font = `700 ${fontSize}px sans-serif`;
    for (const [
      index,
      { position, months: heard, plays, artist, favorite },
    ] of data.galaxy.entries()) {
      const x = position[0] - 0.5;
      const y = position[1] - 0.5;
      const z = position[2] - 0.5;
      const side = z * c - x * s;
      const distance = side * up - y * forward;
      const zoom = (800 * depth) / (1.04 - distance * 0.54);
      const px = 400 + (x * c + z * s) * zoom;
      const py = 400 + (y * up + side * forward) * zoom;
      const bright = Boolean(heard & (1 << current));
      const size =
        (1.5 + 7 * Math.sqrt(plays / max)) * (1 + distance * 0.5) * (favorite ? 1.24 : 1);
      ctx.globalAlpha = bright ? 1 : 0.24;
      const prev = artists.get(artist);
      if (prev) {
        ctx.beginPath();
        ctx.moveTo(...prev);
        ctx.lineTo(px, py);
        ctx.strokeStyle = "#ae9bff55";
        ctx.stroke();
      }
      artists.set(artist, [px, py]);
      ctx.fillStyle = !bright ? "#b8aaff" : favorite ? "#ffe370" : "#cbffea";
      ctx.beginPath();
      ctx.arc(px, py, size, 0, 2 * Math.PI);
      ctx.fill();
      if (bright && favorite) {
        const flare = size * (2.1 + 0.6 * Math.cos(time * 3 + index));
        ctx.fillRect(px - flare, py - 0.7, 2 * flare, 1.4);
        ctx.fillRect(px - 0.7, py - flare, 1.4, 2 * flare);
      }
      if (bright && size > 3) {
        ctx.globalAlpha = 0.17;
        ctx.beginPath();
        ctx.arc(px, py, size * (2.1 + 0.4 * Math.sin(time * 4 + index)), 0, 2 * Math.PI);
        ctx.fill();
      }
      const order = anchors.indexOf(index);
      if (order !== -1) {
        const name = artist.length > 16 ? artist.slice(0, 15) + "…" : artist;
        const halfWidth = Math.min(230, ctx.measureText(name).width) / 2 + 6;
        labels[order] = {
          name,
          x: Math.min(800 - halfWidth, Math.max(halfWidth, px)),
          y: Math.max(fontSize, py - 23),
          halfWidth,
        };
      }
    }
    ctx.save();
    ctx.fillStyle = "#fff";
    ctx.strokeStyle = "#121019";
    ctx.lineWidth = 6;
    ctx.lineJoin = "round";
    ctx.textAlign = "center";
    for (const [order, { name, x, y, halfWidth }] of labels.entries()) {
      // Fade a lower-ranked caption near an overlap without replacing its anchor.
      let room = 1;
      for (let i = 0; i < order; i++) {
        const other = labels[i];
        const dx = Math.abs(x - other.x) - halfWidth - other.halfWidth;
        const dy = Math.abs(y - other.y) - fontSize * 1.25;
        room = Math.min(room, Math.max(dx, dy) / fontSize);
      }
      if (room <= 0) continue;
      ctx.globalAlpha = room * room * (3 - 2 * room);
      ctx.strokeText(name, x, y, 230);
      ctx.fillText(name, x, y, 230);
    }
    ctx.restore();
  });
  return (
    <>
      <h2>{t("year.galaxy")}</h2>
      <canvas className="year-galaxy" width="800" height="800" ref={canvas} aria-hidden />
      <p className="year-label">{monthName(data.year, month + 1, locale)}</p>
    </>
  );
}
