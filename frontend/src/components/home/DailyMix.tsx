// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { ChevronRightIcon } from "lucide-react";
import type { Route } from "next";
import { PrefetchLink as Link } from "@/components/PrefetchLink";
import { useId } from "react";
import { cn } from "@/lib/cn";
import { formatArtists, formatDuration } from "@/lib/format";
import { useFormat } from "@/lib/useFormat";
import { PlayingGlyph } from "@/components/PlaybackIndicators";
import { useTrackPlayback } from "@/lib/playback/usePlayback";
import type { HomeBlock } from "@/lib/types";
import { useT } from "@/contexts/I18nContext";
import { TrackCover } from "@/components/Cover";
import { PlayAllButton } from "@/components/PlayAllButton";
import { PlayBadge } from "@/components/PlayBadge";

export const HERO_PREVIEW_SIZE = 3;

const BYLINE_ARTISTS = 3;

export function leadArtists(tracks: { artistName: string }[], limit = BYLINE_ARTISTS) {
  const names = [...new Set(tracks.map((track) => track.artistName))];
  return { names: names.slice(0, limit), more: names.length > limit };
}

export function DailyMix<T extends string>({
  block,
  title,
  href,
}: {
  block: HomeBlock;
  title: string;
  href?: Route<T>;
}) {
  const t = useT();
  const id = useId();
  const headingId = `${id}-title`;
  const artistDescriptionId = `${id}-artists`;
  const format = useFormat();
  const { currentTrackId, playTrack, soundingNow } = useTrackPlayback();

  const tracks = block.tracks ?? [];
  const lead = tracks[0];
  const collage = tracks
    .filter((track) => track.hasCover)
    .filter(
      (track, index, covered) =>
        covered.findIndex(
          (other) => (other.albumId ?? other.id) === (track.albumId ?? track.id),
        ) === index,
    )
    .slice(0, 4);

  if (!lead) return null;

  const total = block.totalCount ?? tracks.length;
  const artists = leadArtists(tracks);
  const seconds =
    tracks.length >= total ? tracks.reduce((sum, track) => sum + track.durationSeconds, 0) : 0;

  const who = artists.more
    ? t("home.artistsAndMore", { artists: artists.names.join(", ") })
    : artists.names.join(", ");
  const size = [
    t("count.tracks", { count: total }),
    seconds > 0 ? format.totalDuration(seconds) : null,
  ]
    .filter(Boolean)
    .join(" · ");

  const heading = (
    <>
      <div className="daily-mix-mosaic" aria-hidden="true">
        {collage.length === 4 ? (
          collage.map((track) => <TrackCover key={track.id} track={track} />)
        ) : (
          <TrackCover track={lead} />
        )}
      </div>
      <div className="min-w-0">
        <h2 id={headingId} className="font-semibold">
          {title}
        </h2>
        <div className="daily-mix-meta">
          <span>{size}</span>
          {href && (
            <span className="daily-mix-link">
              {t("action.seeAll")}
              <ChevronRightIcon size={14} aria-hidden="true" />
            </span>
          )}
        </div>
      </div>
    </>
  );

  return (
    <section
      className="daily-mix"
      aria-labelledby={headingId}
      aria-describedby={artistDescriptionId}
    >
      <div className="daily-mix-header">
        {href ? (
          <Link href={href} className="daily-mix-heading" aria-labelledby={headingId}>
            {heading}
          </Link>
        ) : (
          <div className="daily-mix-heading">{heading}</div>
        )}
        <PlayAllButton tracks={tracks} name={title} />
      </div>
      <p id={artistDescriptionId} className="sr-only">
        {who}
      </p>
      <div className="daily-mix-preview">
        <ol aria-label={title}>
          {tracks.slice(0, HERO_PREVIEW_SIZE).map((track) => {
            const current = currentTrackId === track.id;
            const playing = soundingNow(track.id);
            return (
              <li key={track.id} className="min-w-0">
                <button
                  type="button"
                  onClick={() => playTrack(track, tracks)}
                  aria-label={[playing ? t("action.pause") : t("action.play"), track.title].join(
                    ": ",
                  )}
                  className="daily-preview-track group"
                >
                  <span className="relative size-11 overflow-hidden rounded-md">
                    <TrackCover track={track} />
                    <PlayBadge
                      size={8}
                      playing={playing}
                      visible={current}
                      className="absolute inset-0 m-auto"
                    />
                  </span>
                  <span className="min-w-0">
                    <span
                      className={cn(
                        "block truncate text-sm font-medium",
                        current && "text-primary",
                      )}
                      title={track.title}
                    >
                      <PlayingGlyph />
                      {track.title}
                    </span>
                    <span className="block truncate text-[0.8125rem] text-muted-foreground">
                      {formatArtists(track)}
                    </span>
                  </span>
                  <span className="text-xs text-muted-foreground tabular-nums">
                    {formatDuration(track.durationSeconds)}
                  </span>
                </button>
              </li>
            );
          })}
        </ol>
      </div>
    </section>
  );
}
