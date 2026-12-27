// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { AudioLinesIcon, HeartIcon, PauseIcon, PlayIcon } from "lucide-react";
import { useMemo, useState } from "react";
import { cn } from "@/lib/cn";
import { formatArtists, genreName } from "@/lib/format";
import {
  DAYPART_HOURS,
  capitalize,
  daypartOf,
  intensity,
  leadingBlanks,
  type Daypart,
} from "@/lib/recap";
import type { Artist, Recap, Track } from "@/lib/types";
import { useFormat } from "@/lib/useFormat";
import { useTrackPlayback, useCollectionPlayback } from "@/lib/playback/usePlayback";
import { useToggleFavorite } from "@/lib/useToggleFavorite";
import { useI18n, useT } from "@/contexts/I18nContext";
import { ArtistCover, TrackCover } from "@/components/Cover";
import { ShareRecap } from "./ShareRecap";

export function Intro({ recap, month }: { recap: Recap; month: string }) {
  const t = useT();
  const track = recap.topTracks.find(({ track }) => track.hasCover)?.track;

  return (
    <>
      <p className="recap-label">{t("recap.chapter.intro")}</p>
      <h2 className="recap-hero">{month}</h2>
      <p className="recap-intro-year">{recap.year}</p>
      <div className="recap-record" aria-hidden="true">
        <div className="recap-record-label">
          {track ? <TrackCover track={track} variant="full" /> : <AudioLinesIcon size={34} />}
        </div>
      </div>
    </>
  );
}

export function Time({ recap }: { recap: Recap }) {
  const { locale, t } = useI18n();
  const format = useFormat();
  const delta =
    recap.previousListenedSeconds == null
      ? null
      : recap.listenedSeconds - recap.previousListenedSeconds;
  const unit = recap.listenedSeconds >= 60 ? "minutes" : "seconds";
  const value = Math.round(recap.listenedSeconds / (unit === "minutes" ? 60 : 1));

  return (
    <>
      <p className="recap-label">{t("recap.time.eyebrow")}</p>
      <h2 className={cn("recap-hero recap-number", value >= 10_000 && "recap-number-compact")}>
        {value.toLocaleString(locale)}
      </h2>
      <p className="recap-lede">{t(`recap.time.${unit}`, { count: value })}</p>
      <ul className="recap-time-stats">
        <li>{t("recap.plays", { count: recap.plays })}</li>
        <li>{t("count.tracks", { count: recap.distinctTracks })}</li>
        <li>{t("count.artists", { count: recap.distinctArtists })}</li>
      </ul>
      {delta !== null && Math.abs(delta) >= 60 && (
        <p>
          {t(delta > 0 ? "recap.time.more" : "recap.time.less", {
            duration: format.totalDuration(Math.abs(delta)),
          })}
        </p>
      )}
    </>
  );
}

export function TopArtist({ recap }: { recap: Recap }) {
  const t = useT();
  const format = useFormat();
  const [lead, ...rest] = recap.topArtists;

  return (
    <>
      <p className="recap-label">{t("recap.artist.eyebrow")}</p>
      <div className="recap-art recap-portrait">
        <ArtistCover artist={lead.artist} variant="full" />
      </div>
      <div>
        <h2>{lead.artist.name}</h2>
        <p>
          {t("recap.artist.together", { duration: format.totalDuration(lead.listenedSeconds) })}
        </p>
      </div>
      <Runners
        entries={rest.map(({ artist, listenedSeconds }) => ({
          id: artist.id,
          name: artist.name,
          detail: format.totalDuration(listenedSeconds),
        }))}
      />
    </>
  );
}

export function TopTrack({ recap }: { recap: Recap }) {
  const t = useT();
  const [lead, ...rest] = recap.topTracks;

  return (
    <>
      <p className="recap-label">{t("recap.track.eyebrow")}</p>
      <PlayableCover track={lead.track} context={recap.topTracks.map(({ track }) => track)} />
      <div>
        <h2>{lead.track.title}</h2>
        <p>
          {formatArtists(lead.track)}{" "}
          <span className="recap-inline-count">{t("recap.times", { count: lead.plays })}</span>
        </p>
      </div>
      <Runners
        entries={rest.map(({ track, plays }) => ({
          id: track.id,
          name: track.title,
          detail: t("recap.times", { count: plays }),
        }))}
      />
    </>
  );
}

function Runners({ entries }: { entries: { id: string; name: string; detail: string }[] }) {
  if (!entries.length) return null;

  return (
    <ol className="recap-rank" start={2}>
      {entries.map(({ id, name, detail }, index) => (
        <li key={id}>
          <span aria-hidden="true">{index + 2}</span>
          <span className="truncate" title={name}>
            {name}
          </span>
          <span>{detail}</span>
        </li>
      ))}
    </ol>
  );
}

function PlayableCover({ track, context }: { track: Track; context: Track[] }) {
  const t = useT();
  const { playTrack, soundingNow } = useTrackPlayback();
  const playing = soundingNow(track.id);

  return (
    <button
      type="button"
      className="recap-art recap-playable"
      onClick={() => playTrack(track, context)}
      aria-label={`${playing ? t("action.pause") : t("action.play")} ${track.title}`}
    >
      <TrackCover track={track} variant="full" />
      <span className="recap-play-glyph">
        {playing ? <PauseIcon size={20} /> : <PlayIcon size={20} fill="currentColor" />}
      </span>
    </button>
  );
}

export function OnRepeat({ track, plays }: { track: Track; plays: number }) {
  const t = useT();
  const toggleFavorite = useToggleFavorite();
  const [optimistic, setOptimistic] = useState<boolean | null>(null);
  const saved = track.isFavorite || optimistic === true;

  return (
    <>
      <p className="recap-label">{t("recap.repeat.title")}</p>
      <h2>{t("recap.repeat.count", { count: plays })}</h2>
      <PlayableCover track={track} context={[track]} />
      <div>
        <p className="recap-lede">{track.title}</p>
        <p>{formatArtists(track)}</p>
      </div>
      <button
        type="button"
        className="recap-action"
        aria-disabled={saved}
        onClick={() => {
          if (!saved) toggleFavorite(track, setOptimistic);
        }}
      >
        <HeartIcon size={17} fill={saved ? "currentColor" : "none"} />
        {t(saved ? "recap.repeat.saved" : "tracks.addToFavorites")}
      </button>
      {optimistic === false && !track.isFavorite && (
        <p role="status">{t("recap.repeat.saveFailed")}</p>
      )}
    </>
  );
}

export function BusiestDay({
  recap,
  peak,
}: {
  recap: Recap;
  peak: { day: number; seconds: number };
}) {
  const { locale, t } = useI18n();
  const format = useFormat();
  const date = new Date(recap.year, recap.month - 1, peak.day);
  // 4 January 2021 was a Monday, matching the first column of the calendar.
  const weekdays = Array.from({ length: 7 }, (_, index) =>
    new Date(2021, 0, index + 4).toLocaleDateString(locale, { weekday: "short" }),
  );

  return (
    <>
      <p className="recap-label">{t("recap.day.eyebrow")}</p>
      <h2>{date.toLocaleDateString(locale, { day: "numeric", month: "long" })}</h2>
      <p>{t("recap.day.note", { duration: format.totalDuration(peak.seconds) })}</p>
      <div className="recap-calendar" aria-hidden="true">
        {weekdays.map((day) => (
          <span key={day} className="recap-weekday">
            {day}
          </span>
        ))}
        {Array.from({ length: leadingBlanks(recap.year, recap.month) }, (_, index) => (
          <span key={`blank-${index}`} />
        ))}
        {recap.daySeconds.map((seconds, index) => {
          const level = intensity(seconds, peak.seconds);
          return (
            <span
              key={index}
              data-peak={index + 1 === peak.day}
              className="recap-day"
              style={{
                backgroundColor: `color-mix(in srgb, currentColor ${Math.round(7 + level * 37)}%, transparent)`,
              }}
            >
              {index + 1}
            </span>
          );
        })}
      </div>
    </>
  );
}

export function Hours({
  hourSeconds,
  daypart,
  share,
}: {
  hourSeconds: number[];
  daypart: Daypart;
  share: number;
}) {
  const t = useT();
  const [from, to] = DAYPART_HOURS[daypart];
  const max = Math.max(...hourSeconds);

  return (
    <>
      <p className="recap-label">{t("recap.hours.eyebrow")}</p>
      <h2>{t(`recap.hours.${daypart}`)}</h2>
      <p>
        {t("recap.hours.note", {
          share: Math.round(share * 100),
          from: `${String(from).padStart(2, "0")}:00`,
          to: `${String(to).padStart(2, "0")}:00`,
        })}
      </p>
      <div className="recap-hours" aria-hidden="true">
        <div>
          {hourSeconds.map((seconds, hour) => (
            <span
              key={hour}
              data-peak={daypartOf(hour) === daypart}
              style={{ height: `${Math.max(3, (seconds / max) * 100)}%` }}
            />
          ))}
        </div>
        <p>
          <span>00:00</span>
          <span>06:00</span>
          <span>12:00</span>
          <span>18:00</span>
        </p>
      </div>
    </>
  );
}

export function Sound({ track }: { track: Track }) {
  const t = useT();

  return (
    <>
      <p className="recap-label">{t("recap.sound.eyebrow")}</p>
      <PlayableCover track={track} context={[track]} />
      <div>
        <h2>{track.title}</h2>
        <p>{formatArtists(track)}</p>
      </div>
      <p>{t("recap.sound.note")}</p>
    </>
  );
}

export function Discoveries({ count, picks }: { count: number; picks: Artist[] }) {
  const { locale, t } = useI18n();

  return (
    <>
      <p className="recap-label">{t("recap.discoveries.eyebrow")}</p>
      {count === 0 ? (
        <>
          <h2>{t("recap.discoveries.none")}</h2>
          <p>{t("recap.discoveries.noneNote")}</p>
        </>
      ) : (
        <>
          <h2 className="recap-hero recap-number">{count.toLocaleString(locale)}</h2>
          <p className="recap-lede">{t("recap.discoveries.artists", { count })}</p>
        </>
      )}
      {picks.length > 0 && (
        <ul className="recap-discoveries">
          {picks.map((artist) => (
            <li key={artist.id}>
              <span>
                <ArtistCover artist={artist} />
              </span>
              <span>{artist.name}</span>
            </li>
          ))}
        </ul>
      )}
    </>
  );
}

export function Summary({ recap, month }: { recap: Recap; month: string }) {
  const t = useT();
  const format = useFormat();
  const { playSet, isCurrentCollection, isPlaying } = useCollectionPlayback();
  const tracks = recap.topTracks.map(({ track }) => track);
  const playing = isPlaying && isCurrentCollection(tracks);
  const heading = t("recap.summary.eyebrow", { month: capitalize(month) });
  const duration = format.totalDuration(recap.listenedSeconds);
  const facts = useMemo(
    () =>
      [
        [t("recap.artist.eyebrow"), recap.topArtists[0]?.artist.name],
        [t("recap.track.eyebrow"), recap.topTracks[0]?.track.title],
        [t("recap.summary.genre"), recap.topGenre && genreName(recap.topGenre)],
      ].filter((fact): fact is [string, string] => Boolean(fact[1])),
    [recap, t],
  );

  return (
    <>
      <p className="recap-label">{recap.year}</p>
      <h2>{heading}</h2>
      <dl className="recap-summary">
        <div>
          <dt>{t("recap.summary.time")}</dt>
          <dd>{duration}</dd>
        </div>
        {facts.map(([label, value]) => (
          <div key={label}>
            <dt>{label}</dt>
            <dd>{value}</dd>
          </div>
        ))}
      </dl>
      <div className="recap-summary-actions">
        {tracks.length > 0 && (
          <button type="button" className="recap-action" onClick={() => playSet(tracks)}>
            {playing ? <PauseIcon size={17} /> : <PlayIcon size={17} fill="currentColor" />}
            {t(playing ? "action.pause" : "recap.summary.play")}
          </button>
        )}
        <ShareRecap
          heading={heading}
          year={recap.year}
          month={recap.month}
          duration={duration}
          durationLabel={t("recap.summary.time")}
          facts={facts}
        />
      </div>
    </>
  );
}
