// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { remotePosition, type RemoteView } from "./connectQueue";
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { remoteActions, type SendCommand } from "./connect";
import type { PlayerActions, PlayerProgress, PlayerState } from "./playerTypes";

export function useRemotePlaybackView({
  selectedId,
  remote,
  available,
  local,
  localActions,
  localProgress,
  send,
  beginPlaylistRadio,
  continueHere,
  patchTrack,
}: {
  selectedId: string | null;
  remote: RemoteView | null;
  available: boolean;
  local: PlayerState;
  localActions: PlayerActions;
  localProgress: PlayerProgress;
  send: SendCommand;
  beginPlaylistRadio: () => () => boolean;
  continueHere: () => Promise<boolean>;
  patchTrack: PlayerActions["patchTrack"];
}) {
  const state = selectedId && remote ? remote.state : local;
  const [now, tick] = useState(0);
  const moving = Boolean(
    selectedId && available && remote?.active.isPlaying && !remote.active.buffering,
  );
  useEffect(() => {
    if (!moving) return;
    const timer = window.setInterval(() => tick(performance.now()), 250);
    return () => clearInterval(timer);
  }, [moving]);

  const clock = useRef({ remote, available });
  useLayoutEffect(() => {
    clock.current = { remote, available };
  }, [remote, available]);
  const getPosition = useCallback(() => {
    const { remote, available } = clock.current;
    return remote ? remotePosition(remote, performance.now(), available) : 0;
  }, []);
  const duration = remote?.state.currentTrack?.durationSeconds ?? 0;
  const position = remote ? remotePosition(remote, now, available) : 0;
  const remoteProgress = useMemo<PlayerProgress>(
    () => ({
      position,
      duration,
      buffered: 0,
      getPosition,
    }),
    [position, duration, getPosition],
  );
  const revision = remote?.active.queueRevision ?? 0;
  const actions = useMemo(
    () =>
      selectedId
        ? remoteActions(
            state,
            // eslint-disable-next-line react-hooks/refs
            { position: 0, duration, buffered: 0, getPosition },
            revision,
            send,
            continueHere,
            patchTrack,
            beginPlaylistRadio,
          )
        : localActions,
    [
      selectedId,
      state,
      duration,
      getPosition,
      revision,
      send,
      beginPlaylistRadio,
      continueHere,
      patchTrack,
      localActions,
    ],
  );
  return { state, actions, progress: selectedId ? remoteProgress : localProgress };
}
