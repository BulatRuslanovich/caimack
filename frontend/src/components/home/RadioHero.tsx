// SPDX-License-Identifier: AGPL-3.0-only

"use client";
import { pressingFilter } from "@/lib/winter";
import type { CSSProperties } from "react";

import { useRecommendations } from "@/lib/useRecommendations";
import { useMutation } from "@tanstack/react-query";
import { LoaderCircleIcon, PauseIcon, PlayIcon } from "lucide-react";
import { usePlayerActions, usePlayerState } from "@/contexts/PlayerContext";
import { useT } from "@/contexts/I18nContext";
import { TrackCover } from "@/components/Cover";
import { NowPlayingBars } from "@/components/PlaybackIndicators";
import { Button } from "@/components/ui/button";
import { formatArtists } from "@/lib/format";
import { trackCoverUrl } from "@/lib/media";
import { VINYL_TURN_SECONDS } from "@/lib/playback/vinylDeck";
import type { Track } from "@/lib/types";
import { useCoverLight } from "@/lib/useCoverTone";

type RadioProps = {
  tracks: Track[];
  offline?: boolean;
  recentAlbums?: ReadonlySet<string>;
};

function EnabledRadioHero({ tracks, offline = false, recentAlbums }: RadioProps) {
  const t = useT();
  const state = usePlayerState();
  const player = usePlayerActions();
  const start = useMutation({ mutationFn: () => player.startRadio() });
  const active = Boolean(state.radioSession);
  const playing = active && state.isPlaying;
  const current = active ? state.currentTrack : null;
  const next = active ? state.nextTrack : null;
  const featured =
    tracks.find((track) => track.hasCover && !recentAlbums?.has(track.albumId ?? track.id)) ??
    tracks.find((track) => track.hasCover) ??
    tracks[0];
  const art = current ?? featured;
  const names = new Set<string>();
  if (featured) names.add(formatArtists(featured));
  for (const track of tracks) {
    if (names.size >= 3) break;
    names.add(formatArtists(track));
  }
  const artists = [...names].filter(Boolean).join(", ");
  const light = useCoverLight(art ? trackCoverUrl(art, "thumb") : null);
  const action = start.isPending
    ? t("menu.radioStarting")
    : playing
      ? t("action.pause")
      : active
        ? t("radio.resume")
        : t("radio.start");

  if (!art) return null;

  return (
    <section
      className="radio-hero"
      style={light}
      data-playing={playing && !state.buffering}
      aria-labelledby="personal-radio-title"
    >
      <div className="radio-copy">
        <h1 id="personal-radio-title" className="radio-title">
          {t("radio.mine")}
        </h1>
        <div className="radio-info">
          <p className="radio-description" aria-hidden={current ? true : undefined}>
            {artists && !offline
              ? t("radio.fromCollection", { artists })
              : t(offline ? "radio.localDescription" : "radio.description")}
          </p>
          <div className="radio-status" role="status">
            {current && (
              <>
                <span className="radio-status-indicator" aria-hidden="true">
                  {playing ? <NowPlayingBars /> : <span className="radio-status-dot" />}
                </span>
                <div className="radio-status-copy">
                  <span className="radio-status-track" title={current.title}>
                    {current.title}
                  </span>
                  <span className="radio-status-caption" title={formatArtists(current)}>
                    {formatArtists(current)} · {playing ? t("radio.onAir") : t("radio.paused")}
                  </span>
                  {next && (
                    <span className="radio-status-caption" title={next.title}>
                      {t("player.upNextNamed", { title: next.title })}
                    </span>
                  )}
                </div>
              </>
            )}
          </div>
        </div>
        <Button
          variant="primary"
          size="auto"
          className="radio-start"
          data-playing={playing}
          disabled={start.isPending}
          aria-busy={start.isPending}
          aria-label={`${t("radio.mine")}: ${action}`}
          onClick={() => (active ? player.toggle() : start.mutate())}
        >
          {start.isPending ? (
            <LoaderCircleIcon size={18} className="motion-safe:animate-spin" aria-hidden="true" />
          ) : playing ? (
            <PauseIcon size={18} className="fill-current" aria-hidden="true" />
          ) : (
            <PlayIcon size={18} className="translate-x-px fill-current" aria-hidden="true" />
          )}
          <span>{action}</span>
        </Button>
      </div>

      <div className="radio-scene" aria-hidden="true">
        <div
          className="radio-platter"
          style={{ "--pressing-filter": pressingFilter(art) } as CSSProperties}
        >
          <div className="record-spin" style={{ animationDuration: `${VINYL_TURN_SECONDS}s` }}>
            <div className="record-label">
              <TrackCover track={art} />
            </div>
          </div>
          <div className="record-sheen" />
        </div>
        <div className="radio-sleeve">
          <TrackCover track={art} />
        </div>
      </div>
    </section>
  );
}

export function RadioHero({ offline = false, ...props }: RadioProps) {
  const enabled = useRecommendations();
  return offline || enabled ? <EnabledRadioHero {...props} offline={offline} /> : null;
}
