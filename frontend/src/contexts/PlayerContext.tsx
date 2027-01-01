// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { canPlayLocally, isDesktop, useDesktopStatus } from "@/desktop/api";

import { useAudiobookExperiment } from "@/lib/audiobookExperiment";
import { recordEvent } from "@/lib/events";
import type { LoadConnectQueue } from "@/lib/playback/connect";
import { connectEqualizer } from "@/lib/playback/equalizer";
import type { TrackEndReason } from "@/lib/playback/playbackEngineTypes";
import {
  advanceIn,
  materializeQueue,
  queueRanks,
  restorePlaybackOrder,
  selectQueueEntry,
  skipQueueToEntry,
  startPlaybackQueue,
} from "@/lib/playback/playerQueue";
import { queueEntries } from "@/lib/playback/queueEntries";
import { radioSourceFor, unpackRadioEntries, withRadioEntry } from "@/lib/playback/radioEntries";
import type {
  PlaybackCollection,
  PlayQueueOptions,
  PlayerActions,
  PlayerNowPlaying,
  PlayerProgress,
  PlayerState,
  QueueSnapshot,
  RadioSessionState,
} from "@/lib/playback/playerTypes";
import {
  playSessionOf,
  radioSource,
  sourceOf,
  tagSource,
  usePlaySource,
} from "@/lib/playback/playSource";
import { ConnectContext, useConnectPlayback } from "@/lib/playback/useConnectPlayback";
import { usePlaybackEngine } from "@/lib/playback/usePlaybackEngine";
import { usePlaybackPreferences } from "@/lib/playback/usePlaybackPreferences";
import { useArtworkNavigation, type ArtworkDirection } from "@/lib/playback/useArtworkNavigation";
import { usePlayerPlatform } from "@/lib/playback/usePlayerPlatform";
import { usePlayerSession } from "@/lib/playback/usePlayerSession";
import { useQueueEditing } from "@/lib/playback/useQueueEditing";
import { useQueueState } from "@/lib/playback/useQueueState";
import { useRadioSession } from "@/lib/playback/useRadioSession";
import { useSleepTimer } from "@/lib/playback/useSleepTimer";
import type { Track } from "@/lib/types";
import { useRequiredContext } from "@/lib/useRequiredContext";
import React, {
  createContext,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { useAuth } from "./AuthContext";
import { AudiobookProvider, BookVolumeContext } from "./AudiobookContext";

import { nextRepeat } from "@/lib/playback/playerTypes";
export type { RepeatMode } from "@/lib/playback/playerTypes";

interface QueueStart {
  index?: number;
  shuffle?: boolean;
  collection?: PlaybackCollection | null;
  radio?: RadioSessionState | null;
  order?: number[];
  positionSeconds?: number;
  playing?: boolean;
  repeat?: PlayerState["repeat"];
}

const PlayerStateContext = createContext<PlayerState | null>(null);

const PlayerActionsContext = createContext<PlayerActions | null>(null);

const PlayerProgressContext = createContext<PlayerProgress | null>(null);

const PlayerClockContext = createContext<PlayerProgress["getPosition"] | null>(null);

const PlayerNowPlayingContext = createContext<PlayerNowPlaying | null>(null);
type QueueView = Pick<
  PlayerState,
  "queue" | "currentIndex" | "isPlaying" | "autoplay" | "radio" | "radioSession"
> & { radioFrom: () => number };
const QueueViewContext = createContext<QueueView | null>(null);
export function useQueueView() {
  return useRequiredContext(QueueViewContext, "useQueueView", "PlayerProvider");
}
const ArtworkDirectionContext = createContext<ArtworkDirection>("next");

export function PlayerProvider({ children }: { children: React.ReactNode }) {
  const { user } = useAuth();
  const userId = user?.id ?? null;
  return (
    <PlayerSessionProvider key={userId ?? "signed-out"} userId={userId}>
      {children}
    </PlayerSessionProvider>
  );
}

function PlayerSessionProvider({
  children,
  userId,
}: {
  children: React.ReactNode;
  userId: string | null;
}) {
  const desktop = useDesktopStatus();
  const audiobookScope = userId && (desktop?.server ? `${desktop.server}\n${userId}` : userId);
  const audiobookExperiment = useAudiobookExperiment(audiobookScope);

  const {
    queue,
    order,
    currentIndex,
    setCurrentIndex,
    shuffle,
    setShuffle,
    repeat,
    setRepeat,
    collection,
    setCollection,
    queueRef,
    orderRef,
    originalRanks,
    setOriginalRanks,
    updateQueue,
    applyQueue,
    editRevision,
    currentTrack,
    nextTrack,
    restoreSession,
  } = useQueueState();
  const [isPlaying, setIsPlaying] = useState(false);
  const [audiobookActive, setAudiobookActive] = useState(false);
  const { preferences, preferenceActions, restorePreferences } = usePlaybackPreferences();
  const { volume, muted, crossfade, smartTransitions, normalizeVolume, autoplay } = preferences;
  const { setVolume, toggleMute } = preferenceActions;
  const [localOutput, setLocalOutput] = useState(true);

  const trackEnded = useRef<(reason: TrackEndReason) => void>(() => {});
  const onTrackEnded = useCallback((reason: TrackEndReason) => trackEnded.current(reason), []);

  const sleep = useSleepTimer(() => setIsPlaying(false));
  const stopsAtTrackEnd = sleep.timer?.kind === "trackEnd";

  const {
    session: radioSession,
    radio,
    start: startRadioSession,
    startPlaylist: preparePlaylistRadio,
    stop: stopRadioSession,
    setFocus: setRadioFocus,
    pin: pinRadioTrack,
    resetRadio,
    restore: restoreRadioSession,
    noteInsert: noteRadioInsert,
    notePrefixRemoval,
    radioFrom,
  } = useRadioSession({
    queue,
    currentIndex,
    repeat,
    autoplay: autoplay && localOutput,
    queueRef,
    orderRef,
    applyQueue: updateQueue,
    setCurrentIndex,
  });

  const {
    audioRefs: [primaryAudioRef, secondaryAudioRef],
    audioProps,
    position,
    duration,
    buffered,
    buffering,
    getPosition,
    trackedPosition,
    seek,
    seekBy,
    scrubBy,
    holdScrub,
    commitScrub,
    getDuration,
    recoverSource,
    startQueue,
    playEntry,
    skipCurrent,
    interruptCurrent,
    resetProgress,
    resumeAt,
  } = usePlaybackEngine({
    currentTrack: localOutput ? currentTrack : null,
    nextTrack: stopsAtTrackEnd || !localOutput ? null : nextTrack,
    crossfade,
    smartTransitions,
    normalizeVolume,
    repeat,
    isPlaying: isPlaying && localOutput,
    setIsPlaying,
    volume: volume * sleep.gain,
    muted,
    onTrackEnded,
  });

  const live = useRef({ currentIndex, shuffle, repeat, radioSession, collection });
  useLayoutEffect(() => {
    live.current = { currentIndex, shuffle, repeat, radioSession, collection };
  });

  usePlayerSession(
    userId,
    {
      queue,
      originalRanks,
      index: currentIndex,
      position,
      ...preferences,
      shuffle,
      repeat,
      radioSession,
      collection,
    },
    { isPlaying, localOutput, editRevision },
    {
      restoreQueue: restoreSession,
      restorePreferences,
      restoreRadio: restoreRadioSession,
      resumeAt,
    },
  );

  useEffect(() => {
    return connectEqualizer(
      [primaryAudioRef.current, secondaryAudioRef.current].filter(
        (element): element is HTMLAudioElement => element !== null,
      ),
    );
  }, [primaryAudioRef, secondaryAudioRef]);

  const replaceQueue = useCallback(
    (tracks: Track[], options: QueueStart = {}) => {
      if (!tracks.length) return;
      const { index = 0, shuffle = live.current.shuffle, radio, order } = options;
      const original = queueEntries(tracks);
      const next = order
        ? materializeQueue(original, order, index)
        : startPlaybackQueue(original, index, shuffle);
      const target = next.queue[next.index];
      if (!target) return;

      resetRadio();
      restoreRadioSession(radio ?? null);
      startQueue(target, options.positionSeconds);
      applyQueue(next.queue, next.order);
      setOriginalRanks(shuffle ? queueRanks(original) : undefined);
      setCollection(options.collection ?? null);
      setShuffle(shuffle);
      if (options.repeat !== undefined) setRepeat(options.repeat);
      setCurrentIndex(next.index);
      setIsPlaying(options.playing ?? true);
    },
    [
      applyQueue,
      resetRadio,
      restoreRadioSession,
      setCollection,
      setCurrentIndex,
      setOriginalRanks,
      setRepeat,
      setShuffle,
      startQueue,
    ],
  );

  const playQueue = useCallback(
    (tracks: Track[], startIndex = 0, options: PlayQueueOptions = {}) => {
      if (isDesktop) {
        const startingId = tracks[startIndex]?.id;
        tracks = tracks.filter((track) => canPlayLocally(track.id));
        if (!tracks.length) return;
        startIndex = Math.max(
          0,
          tracks.findIndex((track) => track.id === startingId),
        );
      }
      if (!tracks.length) return stopRadioSession();
      replaceQueue(
        tracks.map((track) => withRadioEntry(track)),
        { ...options, index: startIndex },
      );
    },
    [replaceQueue, stopRadioSession],
  );

  const playTrack = useCallback(
    (track: Track, contextTracks?: Track[]) => {
      if (!canPlayLocally(track.id)) return;
      if (contextTracks && contextTracks.length > 0) {
        const index = contextTracks.findIndex((candidate) => candidate.id === track.id);
        playQueue(contextTracks, index >= 0 ? index : 0);
        return;
      }

      playQueue([track], 0);
    },
    [playQueue],
  );

  const advance = useCallback(
    (direction: 1 | -1, { auto = false }: { auto?: boolean } = {}) => {
      const { currentIndex, repeat } = live.current;
      const order = isDesktop
        ? orderRef.current.filter(
            (index) => index === currentIndex || canPlayLocally(queueRef.current[index].id),
          )
        : orderRef.current;
      const step = advanceIn(order, currentIndex, direction, repeat === "all");

      switch (step.kind) {
        case "none":
          return;

        case "restart":
          seek(0);
          return;

        case "stop":
          setIsPlaying(false);
          if (auto) seek(0);
          return;

        case "play":
          if (!auto && direction === 1) skipCurrent();
          setCurrentIndex(step.index);
          playEntry(queueRef.current[step.index]);
      }
    },
    [orderRef, playEntry, queueRef, seek, setCurrentIndex, skipCurrent],
  );

  const { choose: chooseSleepTimer } = sleep;

  useLayoutEffect(() => {
    trackEnded.current = (reason) => {
      const replay = repeat === "one" && reason === "completed";
      if (stopsAtTrackEnd) {
        chooseSleepTimer(null);
        setIsPlaying(false);
        // Cue the entry that would have played next, without starting it.
        const step = advanceIn(orderRef.current, currentIndex, 1, repeat === "all");
        const index = !replay && step.kind === "play" ? step.index : currentIndex;
        const track = queueRef.current[index];
        if (track) startQueue(track);
        setCurrentIndex(index);
      } else if (replay && currentTrack) {
        playEntry(currentTrack);
      } else {
        advance(1, { auto: true });
      }
    };
  }, [
    advance,
    chooseSleepTimer,
    currentIndex,
    currentTrack,
    orderRef,
    playEntry,
    queueRef,
    repeat,
    setCurrentIndex,
    startQueue,
    stopsAtTrackEnd,
  ]);

  const startRadio = useCallback(
    async (seedTrack?: Track | null, signal?: AbortSignal) => {
      const result = await startRadioSession(seedTrack, signal);
      if (result) {
        tagSource(
          result.tracks.filter((track) => track.id !== seedTrack?.id).map((track) => track.id),
          radioSourceFor(result.session.mode),
          result.session.sessionId ?? undefined,
        );
        replaceQueue(result.tracks, { radio: result.session });
      }
      return result !== null;
    },
    [replaceQueue, startRadioSession],
  );

  const startPlaylistRadio = useCallback<PlayerActions["startPlaylistRadio"]>(
    async (id, members) => {
      const result = await preparePlaylistRadio(id, members);
      if (result.status !== "ready") return result.status;
      replaceQueue(result.tracks, { radio: result.session });
      return "started";
    },
    [preparePlaylistRadio, replaceQueue],
  );

  const next = useCallback(() => advance(1), [advance]);
  const previous = useCallback(() => {
    const position = getPosition();
    const current = live.current;
    const replay = (index: number) => {
      const track = queueRef.current[index];
      if (track && sourceOf(track.id)?.startsWith("radio")) {
        recordEvent({
          type: "trackReplayed",
          trackId: track.id,
          durationSeconds: track.durationSeconds,
          source: sourceOf(track.id),
          sessionId: playSessionOf(track.id),
        });
      }
    };
    if (position > 3) {
      if (position >= 30) replay(current.currentIndex);
      seek(0);
      return;
    }
    const step = advanceIn(orderRef.current, current.currentIndex, -1, current.repeat === "all");
    if (step.kind === "play") replay(step.index);
    advance(-1);
  }, [advance, getPosition, orderRef, queueRef, seek]);

  const toggle = useCallback(() => {
    if (!queueRef.current[live.current.currentIndex]) return;

    recoverSource();
    setIsPlaying((playing) => !playing);
  }, [queueRef, recoverSource]);

  const play = useCallback(() => {
    recoverSource();
    setIsPlaying(true);
  }, [recoverSource]);
  const pause = useCallback(() => setIsPlaying(false), []);

  const toggleShuffle = useCallback(() => {
    const { currentIndex, shuffle } = live.current;
    const nowShuffled = !shuffle;

    setOriginalRanks(nowShuffled ? queueRanks(queueRef.current) : undefined);
    const next = nowShuffled
      ? startPlaybackQueue(queueRef.current, currentIndex, true)
      : restorePlaybackOrder(queueRef.current, currentIndex, originalRanks);
    applyQueue(next.queue, next.order);
    setCurrentIndex(next.index);
    setShuffle(nowShuffled);
  }, [applyQueue, originalRanks, setOriginalRanks, queueRef, setCurrentIndex, setShuffle]);

  const setShuffleMode = useCallback(
    (enabled: boolean) => {
      if (live.current.shuffle !== enabled) toggleShuffle();
    },
    [toggleShuffle],
  );

  const cycleRepeat = useCallback(() => {
    setRepeat(nextRepeat);
  }, [setRepeat]);

  const { addToQueue, playNext, removeFromQueue, moveInQueue, patchTrack } = useQueueEditing({
    pinRadioTrack,
    queueRef,
    orderRef,
    live,
    applyQueue,
    updateQueue,
    setCurrentIndex,
    noteRadioInsert,
  });

  const snapshotQueue = useCallback(
    (): QueueSnapshot => ({
      queue: queueRef.current,
      originalRanks,
      order: [...orderRef.current],
      index: live.current.currentIndex,
      position: trackedPosition(),
      radioFrom: radioFrom(),
      radioSession: live.current.radioSession,
      collection: live.current.collection,
    }),
    [orderRef, originalRanks, queueRef, radioFrom, trackedPosition],
  );

  const restoreQueue = useCallback(
    (snapshot: QueueSnapshot) => {
      resumeAt(snapshot.queue[snapshot.index]?.id, snapshot.position);
      restoreRadioSession(snapshot.radioSession, snapshot.radioFrom);

      const next = materializeQueue(snapshot.queue, snapshot.order, snapshot.index);
      applyQueue(next.queue, next.order);
      setOriginalRanks(live.current.shuffle ? snapshot.originalRanks : undefined);
      setCollection(next.queue.length ? (snapshot.collection ?? null) : null);
      setCurrentIndex(next.index);
    },
    [applyQueue, restoreRadioSession, resumeAt, setCollection, setCurrentIndex, setOriginalRanks],
  );

  const clearQueue = useCallback(() => {
    interruptCurrent();
    stopRadioSession();
    resetRadio();

    applyQueue([], []);
    setOriginalRanks(undefined);
    setCurrentIndex(-1);
    setIsPlaying(false);
    resetProgress();
  }, [
    applyQueue,
    interruptCurrent,
    setOriginalRanks,
    resetProgress,
    resetRadio,
    setCurrentIndex,
    stopRadioSession,
  ]);

  const jumpTo = useCallback(
    (index: number) => {
      if (index < 0 || index >= queueRef.current.length) return;

      const next = selectQueueEntry(queueRef.current, live.current.currentIndex, index);
      applyQueue(next.queue, next.order);
      setCurrentIndex(next.index);
      playEntry(next.queue[next.index]);
    },
    [applyQueue, playEntry, queueRef, setCurrentIndex],
  );

  const skipQueueTo = useCallback(
    (index: number) => {
      const next = skipQueueToEntry(queueRef.current, live.current.currentIndex, index);
      if (!next) return;
      notePrefixRemoval(index);
      applyQueue(next.queue, next.order);
      setCurrentIndex(next.index);
      playEntry(next.queue[next.index]);
    },
    [applyQueue, notePrefixRemoval, playEntry, queueRef, setCurrentIndex],
  );

  const state = useMemo<PlayerState>(
    () => ({
      queue,
      queueOrder: order,
      currentTrack,
      nextTrack,
      currentIndex,
      isPlaying,
      buffering,
      ...preferences,
      shuffle,
      repeat,
      sleepTimer: sleep.timer,
      radio,
      radioSession,
      collection,
    }),
    [
      queue,
      order,
      currentTrack,
      nextTrack,
      currentIndex,
      isPlaying,
      buffering,
      preferences,
      shuffle,
      repeat,
      sleep.timer,
      radio,
      radioSession,
      collection,
    ],
  );

  const actions = useMemo<PlayerActions>(
    () => ({
      playQueue,
      playTrack,
      toggle,
      pause,
      next,
      previous,
      seek,
      seekBy,
      scrubBy,
      holdScrub,
      commitScrub,
      getDuration,
      ...preferenceActions,
      toggleShuffle,
      setShuffle: setShuffleMode,
      cycleRepeat,
      setSleepTimer: chooseSleepTimer,
      addToQueue,
      playNext,
      removeFromQueue,
      moveInQueue,
      clearQueue,
      jumpTo,
      skipQueueTo,
      patchTrack,
      snapshotQueue,
      restoreQueue,
      startRadio,
      startPlaylistRadio,
      setRadioFocus,
    }),
    [
      playQueue,
      playTrack,
      toggle,
      pause,
      next,
      previous,
      seek,
      seekBy,
      scrubBy,
      holdScrub,
      commitScrub,
      getDuration,
      preferenceActions,
      toggleShuffle,
      setShuffleMode,
      cycleRepeat,
      chooseSleepTimer,
      addToQueue,
      playNext,
      removeFromQueue,
      moveInQueue,
      clearQueue,
      jumpTo,
      skipQueueTo,
      patchTrack,
      snapshotQueue,
      restoreQueue,
      startRadio,
      startPlaylistRadio,
      setRadioFocus,
    ],
  );

  const progress = useMemo<PlayerProgress>(
    () => ({ position, duration, buffered, getPosition }),
    [position, duration, buffered, getPosition],
  );

  const output = useCallback(
    (enabled: boolean) => {
      setLocalOutput(enabled);
      if (!enabled) {
        setIsPlaying(false);
        stopRadioSession();
        chooseSleepTimer(null);
      }
    },
    [stopRadioSession, chooseSleepTimer],
  );
  const load = useCallback<LoadConnectQueue>(
    (tracks, command) => {
      if (command.radio && !command.radio.playlistId) {
        tagSource(
          Object.keys(command.radio.reasons),
          radioSource(Boolean(command.radio.seedTrackId)),
        );
      }
      replaceQueue(unpackRadioEntries(tracks, command.radio), command);
    },
    [replaceQueue],
  );
  const connected = useConnectPlayback(
    userId,
    state,
    actions,
    progress,
    output,
    load,
    audiobookExperiment.receive,
  );
  const artwork = useArtworkNavigation(
    connected.state,
    connected.actions,
    connected.progress.getPosition,
  );

  usePlayerPlatform(
    { ...connected, actions: artwork.actions },
    play,
    setIsPlaying,
    !audiobookActive,
  );

  const currentTrackId = connected.state.currentTrack?.id ?? null;
  const currentAlbumId = connected.state.currentTrack?.albumId ?? null;
  const displayedPlaying = connected.state.isPlaying;
  const nowPlaying = useMemo<PlayerNowPlaying>(
    () => ({
      currentTrackId,
      currentAlbumId,
      isPlaying: displayedPlaying,
      collection: connected.state.collection,
    }),
    [currentTrackId, currentAlbumId, displayedPlaying, connected.state.collection],
  );

  const bookVolume = useMemo(
    () => ({ volume, muted, setVolume, toggleMute }),
    [volume, muted, setVolume, toggleMute],
  );
  const {
    queue: shownQueue,
    currentIndex: shownIndex,
    autoplay: shownAutoplay,
    radio: shownRadio,
    radioSession: shownSession,
  } = connected.state;
  const remote = connected.controls.selectedId !== null;
  const queueView = useMemo(
    () => ({
      queue: shownQueue,
      currentIndex: shownIndex,
      isPlaying: displayedPlaying,
      autoplay: shownAutoplay,
      radio: shownRadio,
      radioSession: shownSession,
      radioFrom: remote ? () => shownQueue.length : radioFrom,
    }),
    [
      shownQueue,
      shownIndex,
      displayedPlaying,
      shownAutoplay,
      shownRadio,
      shownSession,
      remote,
      radioFrom,
    ],
  );
  return (
    <ConnectContext.Provider value={connected.controls}>
      <PlayerStateContext.Provider value={connected.state}>
        <PlayerActionsContext.Provider value={artwork.actions}>
          <PlayerNowPlayingContext.Provider value={nowPlaying}>
            <PlayerClockContext.Provider value={connected.progress.getPosition}>
              <PlayerProgressContext.Provider value={connected.progress}>
                <ArtworkDirectionContext.Provider value={artwork.direction}>
                  <QueueViewContext.Provider value={queueView}>
                    <BookVolumeContext.Provider value={bookVolume}>
                      <AudiobookProvider
                        key={audiobookScope}
                        scope={audiobookScope}
                        serverOnline={desktop?.online ?? true}
                        enabled={audiobookExperiment.enabled}
                        experimentReady={audiobookExperiment.ready}
                        musicPlaying={displayedPlaying}
                        pauseMusic={connected.pauseForAudiobook}
                        onActiveChange={setAudiobookActive}
                      >
                        {children}
                      </AudiobookProvider>
                    </BookVolumeContext.Provider>
                  </QueueViewContext.Provider>
                </ArtworkDirectionContext.Provider>
              </PlayerProgressContext.Provider>
            </PlayerClockContext.Provider>
          </PlayerNowPlayingContext.Provider>
          <audio ref={primaryAudioRef} {...audioProps} />
          <audio ref={secondaryAudioRef} {...audioProps} />
        </PlayerActionsContext.Provider>
      </PlayerStateContext.Provider>
    </ConnectContext.Provider>
  );
}

export function usePlayerState(): PlayerState {
  return useRequiredContext(PlayerStateContext, "usePlayerState", "PlayerProvider");
}

export function useArtworkDirection(): ArtworkDirection {
  return React.useContext(ArtworkDirectionContext);
}

export function usePlayerActions(): PlayerActions {
  const actions = useRequiredContext(PlayerActionsContext, "usePlayerActions", "PlayerProvider");
  const source = usePlaySource();

  return useMemo(
    () => ({
      ...actions,
      playTrack: (track: Track, contextTracks?: Track[]) => {
        tagSource(
          (contextTracks ?? [track]).map((item) => item.id),
          source,
        );
        actions.playTrack(track, contextTracks);
      },
      playQueue: (tracks: Track[], startIndex?: number, options?: PlayQueueOptions) => {
        tagSource(
          tracks.map((track) => track.id),
          source,
        );
        actions.playQueue(tracks, startIndex, options);
      },
    }),
    [actions, source],
  );
}

export function usePlayer(): PlayerState & PlayerActions {
  const state = usePlayerState();
  const actions = usePlayerActions();
  return useMemo(() => ({ ...state, ...actions }), [state, actions]);
}

export function usePlayerProgress(): PlayerProgress {
  return useRequiredContext(PlayerProgressContext, "usePlayerProgress", "PlayerProvider");
}

export function usePlayerClock(): PlayerProgress["getPosition"] {
  return useRequiredContext(PlayerClockContext, "usePlayerClock", "PlayerProvider");
}

export function useNowPlaying(): PlayerNowPlaying {
  return useRequiredContext(PlayerNowPlayingContext, "useNowPlaying", "PlayerProvider");
}
