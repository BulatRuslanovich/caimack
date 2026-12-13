// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { canPlayLocally, isDesktop, useDesktopStatus } from "@/desktop/api";

import { api } from "@/lib/api";
import { useAudiobookExperiment } from "@/lib/audiobookExperiment";
import { deviceId, recordEvent } from "@/lib/events";
import { connectEqualizer } from "@/lib/playback/equalizer";
import type { TrackEndReason } from "@/lib/playback/playbackEngineTypes";
import {
  advanceIn,
  materializeQueue,
  queueRanks,
  restorePlaybackOrder,
  selectQueueEntry,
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
import type { PlaybackHandoff, Track } from "@/lib/types";
import { useRequiredContext } from "@/lib/useRequiredContext";
import { useToast } from "@/lib/useToast";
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
const PlayerQueueContext = createContext<Track[] | null>(null);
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
  const { notifyError } = useToast();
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
  const {
    volume,
    setVolumeState,
    muted,
    setMuted,
    crossfade,
    setCrossfade,
    smartTransitions,
    setSmartTransitions,
    normalizeVolume,
    setNormalizeVolume,
    autoplay,
    setAutoplay,
    restorePreferences,
  } = usePlaybackPreferences();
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
      volume,
      muted,
      shuffle,
      repeat,
      crossfade,
      smartTransitions,
      normalizeVolume,
      autoplay,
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
    connectEqualizer(
      [primaryAudioRef.current, secondaryAudioRef.current].filter(
        (element): element is HTMLAudioElement => element !== null,
      ),
    );
  }, [primaryAudioRef, secondaryAudioRef]);

  const replaceQueue = useCallback(
    (
      tracks: Track[],
      startIndex = 0,
      shuffled = live.current.shuffle,
      session?: RadioSessionState,
      sourceCollection?: PlaybackCollection,
    ) => {
      if (tracks.length === 0) return;

      const safeIndex = Math.min(Math.max(startIndex, 0), tracks.length - 1);

      resetRadio();
      if (session) restoreRadioSession(session);
      const original = queueEntries(tracks);
      setOriginalRanks(shuffled ? queueRanks(original) : undefined);
      startQueue(original[safeIndex]);
      const next = startPlaybackQueue(original, safeIndex, shuffled);
      applyQueue(next.queue, next.order);
      setCollection(sourceCollection ?? null);
      setShuffle(shuffled);
      setCurrentIndex(next.index);
      setIsPlaying(true);
    },
    [
      applyQueue,
      setOriginalRanks,
      resetRadio,
      restoreRadioSession,
      setCollection,
      setCurrentIndex,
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
      stopRadioSession();
      replaceQueue(
        tracks.map((track) => withRadioEntry(track)),
        startIndex,
        options.shuffle,
        undefined,
        options.collection,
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
        replaceQueue(result.tracks, 0, undefined, result.session);
      }
      return result !== null;
    },
    [replaceQueue, startRadioSession],
  );

  const startPlaylistRadio = useCallback<PlayerActions["startPlaylistRadio"]>(
    async (id, members) => {
      const result = await preparePlaylistRadio(id, members);
      if (result.status !== "ready") return result.status;
      replaceQueue(result.tracks, 0, undefined, result.session);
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

  const setVolume = useCallback(
    (next: number) => {
      const clamped = Math.max(0, Math.min(1, next));
      setVolumeState(clamped);
      if (clamped > 0) setMuted(false);
    },
    [setMuted, setVolumeState],
  );

  const toggleMute = useCallback(() => setMuted((value) => !value), [setMuted]);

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

  const takeOver = useCallback(
    (
      handoff: PlaybackHandoff,
      playing = true,
      original: Track[] = handoff.tracks,
      session?: RadioSessionState,
      sourceCollection?: PlaybackCollection | null,
    ) => {
      const { tracks, index, positionSeconds } = handoff;
      const target = tracks[index];
      if (!target) return;

      stopRadioSession();
      resetRadio();
      if (session) restoreRadioSession(session);
      startQueue(target, positionSeconds);

      applyQueue(
        tracks,
        tracks.map((_, position) => position),
      );
      setOriginalRanks(
        handoff.shuffle ? queueRanks(original === tracks ? queueRef.current : original) : undefined,
      );
      setShuffle(handoff.shuffle);
      setCollection(sourceCollection ?? null);
      setRepeat(handoff.repeat);
      setCurrentIndex(index);

      setIsPlaying(playing);
    },
    [
      applyQueue,
      queueRef,
      setOriginalRanks,
      resetRadio,
      restoreRadioSession,
      setCollection,
      setCurrentIndex,
      setRepeat,
      setShuffle,
      startQueue,
      stopRadioSession,
    ],
  );

  const continueHere = useCallback(async () => {
    try {
      takeOver(await api.handoff(deviceId()));
      return true;
    } catch (error) {
      notifyError(error);
      return false;
    }
  }, [notifyError, takeOver]);

  const state = useMemo<PlayerState>(
    () => ({
      queue,
      queueOrder: order,
      currentTrack,
      nextTrack,
      currentIndex,
      isPlaying,
      buffering,
      volume,
      muted,
      shuffle,
      repeat,
      crossfade,
      smartTransitions,
      normalizeVolume,
      autoplay,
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
      volume,
      muted,
      shuffle,
      repeat,
      crossfade,
      smartTransitions,
      normalizeVolume,
      autoplay,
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
      setVolume,
      toggleMute,
      toggleShuffle,
      setShuffle: setShuffleMode,
      cycleRepeat,
      setCrossfade,
      setSmartTransitions,
      setNormalizeVolume,
      setSleepTimer: chooseSleepTimer,
      setAutoplay,
      addToQueue,
      playNext,
      removeFromQueue,
      moveInQueue,
      clearQueue,
      jumpTo,
      patchTrack,
      snapshotQueue,
      restoreQueue,
      startRadio,
      startPlaylistRadio,
      setRadioFocus,
      continueHere,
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
      setVolume,
      toggleMute,
      toggleShuffle,
      setShuffleMode,
      cycleRepeat,
      setCrossfade,
      setSmartTransitions,
      setNormalizeVolume,
      chooseSleepTimer,
      setAutoplay,
      addToQueue,
      playNext,
      removeFromQueue,
      moveInQueue,
      clearQueue,
      jumpTo,
      patchTrack,
      snapshotQueue,
      restoreQueue,
      startRadio,
      startPlaylistRadio,
      setRadioFocus,
      continueHere,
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
  const load = useCallback(
    (
      tracks: Track[],
      command: Extract<import("@/lib/playback/connect").ConnectCommand, { type: "play" }>,
    ) => {
      const original = queueEntries(unpackRadioEntries(tracks, command.radio));
      const next = command.order
        ? materializeQueue(original, command.order, command.index)
        : startPlaybackQueue(original, command.index, command.shuffle);
      if (command.radio && !command.radio.playlistId) {
        tagSource(
          Object.keys(command.radio.reasons),
          radioSource(Boolean(command.radio.seedTrackId)),
        );
      }
      takeOver(
        {
          deviceId: deviceId(),
          deviceName: "",
          tracks: next.queue,
          index: next.index,
          positionSeconds: command.positionSeconds,
          shuffle: command.shuffle,
          repeat: command.repeat,
        },
        command.playing,
        original,
        command.radio ?? undefined,
        command.collection,
      );
    },
    [takeOver],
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
  const automaticTrackKey = useMemo(
    () =>
      Object.keys(connected.state.radioSession?.reasons ?? {})
        .filter((id) => !connected.state.radioSession?.manualTrackIds?.includes(id))
        .sort()
        .join(","),
    [connected.state.radioSession],
  );
  const automaticTrackIds = useMemo(
    () => (automaticTrackKey ? automaticTrackKey.split(",") : []),
    [automaticTrackKey],
  );

  const nowPlaying = useMemo<PlayerNowPlaying>(
    () => ({
      currentTrackId,
      currentAlbumId,
      isPlaying: displayedPlaying,
      automaticTrackIds,
      collection: connected.state.collection,
    }),
    [
      currentTrackId,
      currentAlbumId,
      displayedPlaying,
      automaticTrackIds,
      connected.state.collection,
    ],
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
                  <PlayerQueueContext.Provider value={connected.state.queue}>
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
                  </PlayerQueueContext.Provider>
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

export function usePlayerQueue(): Track[] {
  return useRequiredContext(PlayerQueueContext, "usePlayerQueue", "PlayerProvider");
}
