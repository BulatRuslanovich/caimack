// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useCallback } from "react";
import type { Track } from "@/lib/types";
import { useNowPlaying, usePlayerActions, useQueueView } from "@/contexts/PlayerContext";
import { matchesCollection } from "./collectionQueue";
import { samePlaybackCollection, type PlaybackCollection } from "./playerTypes";

export function useTrackPlayback() {
  const { currentTrackId, isPlaying } = useNowPlaying();
  const player = usePlayerActions();

  const playTrack = useCallback(
    (track: Track, context?: Track[]) => {
      if (currentTrackId === track.id) {
        player.toggle();
        return;
      }

      player.playTrack(track, context);
    },
    [currentTrackId, player],
  );

  const soundingNow = useCallback(
    (trackId: string) => currentTrackId === trackId && isPlaying,
    [currentTrackId, isPlaying],
  );

  return { currentTrackId, playTrack, soundingNow };
}

export function useCollectionPlayback(collection?: PlaybackCollection) {
  const { currentTrackId, isPlaying, collection: activeCollection } = useNowPlaying();
  const { queue, radioSession } = useQueueView();
  const player = usePlayerActions();

  const isCurrentCollection = useCallback(
    (tracks: Track[]) =>
      (!collection || !activeCollection || samePlaybackCollection(collection, activeCollection)) &&
      matchesCollection(tracks, queue, currentTrackId, radioSession),
    [activeCollection, collection, currentTrackId, queue, radioSession],
  );

  const playSet = useCallback(
    (tracks: Track[], startIndex = 0) => {
      if (tracks.length === 0) return;

      if (isCurrentCollection(tracks)) {
        player.toggle();
        return;
      }

      if (collection) player.playQueue(tracks, startIndex, { collection });
      else player.playQueue(tracks, startIndex);
    },
    [collection, isCurrentCollection, player],
  );

  return { isPlaying, playSet, isCurrentCollection };
}
