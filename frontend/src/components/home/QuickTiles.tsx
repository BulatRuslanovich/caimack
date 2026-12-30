// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { PlaySource } from "@/lib/playback/playSource";
import { useShelfImpression } from "@/lib/useShelfImpression";
import { formatArtists } from "@/lib/format";
import { trackCoverUrl } from "@/lib/media";
import type { HomeBlock, Track } from "@/lib/types";
import { useTrackPlayback } from "@/lib/playback/usePlayback";
import { useT } from "@/contexts/I18nContext";
import { Shelf } from "../Shelf";
import { TrackCover } from "../Cover";
import { AlbumCard, Card } from "../MediaCard";
import { PlayBadge } from "../PlayBadge";

export function QuickTiles({ blocks }: { blocks: HomeBlock[] }) {
  const t = useT();
  const ref = useShelfImpression<HTMLDivElement>("home:quickTiles");
  const tiles = blocks
    .filter((block) => block.layout !== "Tile")
    .flatMap((block) => {
      const tracks = block.tracks ?? [];
      return [
        ...(block.albums ?? []).map((album) => <AlbumCard key={album.id} album={album} />),
        ...tracks.map((track) => <TrackTile key={track.id} track={track} context={tracks} />),
      ].map((tile) => (
        <PlaySource key={`${block.key}:${tile.key}`} value={`home:${block.baseKey}`}>
          {tile}
        </PlaySource>
      ));
    });

  if (!tiles.length) return null;
  return (
    <div ref={ref} className="home-recent">
      <Shelf title={t("home.quickPicks")} href="/recently-played" wholeCards>
        {tiles.slice(0, 12)}
      </Shelf>
    </div>
  );
}

function TrackTile({ track, context }: { track: Track; context: Track[] }) {
  const { currentTrackId, playTrack, soundingNow } = useTrackPlayback();
  const current = currentTrackId === track.id;
  const playing = soundingNow(track.id);
  const t = useT();
  return (
    <Card
      current={current}
      actionLabel={[
        playing ? t("action.pause") : t("action.play"),
        track.title,
        formatArtists(track),
      ].join(": ")}
      title={track.title}
      subtitle={formatArtists(track)}
      onClick={() => playTrack(track, context)}
      cover={<TrackCover track={track} />}
      toneSrc={trackCoverUrl(track, "thumb")}
      action={
        <PlayBadge playing={playing} visible={current} className="absolute right-2.5 bottom-2.5" />
      }
    />
  );
}
