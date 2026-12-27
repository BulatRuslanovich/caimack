// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { PlayingGlyph } from "@/components/PlaybackIndicators";
import { PauseIcon, PlayIcon } from "lucide-react";
import { cn } from "@/lib/cn";
import { formatArtists, formatDuration } from "@/lib/format";
import type { Track } from "@/lib/types";
import { useTrackPlayback } from "@/lib/playback/usePlayback";
import { TrackCover } from "@/components/Cover";
import { isDesktop } from "@/desktop/runtime";
import { DownloadBadge } from "@/desktop/offline";

export function RankedList({
  tracks,
  ranked = true,
  showArtist = true,
  density = "regular",
  className,
}: {
  tracks: Track[];
  ranked?: boolean;
  showArtist?: boolean;
  density?: "regular" | "compact";
  className?: string;
}) {
  const compact = density === "compact";

  const { currentTrackId, playTrack, soundingNow } = useTrackPlayback();

  return (
    <ol
      className={cn(
        "grid grid-cols-2 gap-x-8 gap-y-0.5 max-md:grid-cols-1",
        compact && "gap-x-6 xl:grid-cols-3",
        className,
      )}
    >
      {tracks.map((track, index) => {
        const playing = soundingNow(track.id);
        const current = currentTrackId === track.id;

        return (
          <li key={track.id}>
            <button
              type="button"
              onClick={() => playTrack(track, tracks)}
              className={cn(
                "ranked-track group grid w-full items-center gap-3 rounded-md px-2 text-left",
                compact ? "py-1.5" : "py-2",
                ranked
                  ? "grid-cols-[2.75rem_3.5rem_minmax(0,1fr)_auto] max-md:grid-cols-[2.25rem_3rem_minmax(0,1fr)_auto]"
                  : compact
                    ? "grid-cols-[2.5rem_minmax(0,1fr)_auto]"
                    : "grid-cols-[3.5rem_minmax(0,1fr)_auto] max-md:grid-cols-[3rem_minmax(0,1fr)_auto]",
                "transition-colors duration-150 ease-brand hover:bg-raised",
              )}
            >
              {ranked && (
                <span
                  className={cn(
                    "text-center font-display text-2xl leading-none text-faint tabular-nums max-md:text-xl",
                    current && "text-primary",
                  )}
                >
                  {index + 1}
                </span>
              )}

              <span
                className={cn(
                  "ranked-track-art relative justify-self-center overflow-hidden rounded-xs",
                  compact ? "size-10" : "size-11",
                )}
              >
                <TrackCover track={track} />
                <span
                  aria-hidden="true"
                  data-sounding={playing || undefined}
                  className={cn(
                    "absolute inset-0 grid place-items-center bg-black/55 text-white",
                    "opacity-0 transition-opacity duration-150 ease-brand group-hover:opacity-100",
                    "group-focus-visible:opacity-100",
                    current && "opacity-100",
                  )}
                >
                  {playing ? <PauseIcon size={16} /> : <PlayIcon size={16} />}
                </span>
              </span>

              <span className="min-w-0">
                <span className={cn("block truncate font-semibold", current && "text-primary")}>
                  <PlayingGlyph />
                  {track.title}
                </span>
                <span className="block truncate text-sm text-muted-foreground">
                  {showArtist ? formatArtists(track) : track.albumTitle}
                </span>
              </span>

              <span className="flex items-center gap-2 text-sm text-faint tabular-nums">
                {formatDuration(track.durationSeconds)}
                {isDesktop && <DownloadBadge id={track.id} />}
              </span>
            </button>
          </li>
        );
      })}
    </ol>
  );
}
