// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useT } from "@/contexts/I18nContext";
import { api } from "@/lib/api";
import { AdaptivePlayback, warmUpHls } from "@/lib/playback/adaptivePlayback";
import { silence, sourceKeyOf } from "@/lib/playback/audioSource";
import { Crossfade } from "@/lib/playback/crossfade";
import { endVinylScratch, resetVinylScratch } from "@/lib/playback/equalizer";
import { normalizationGain } from "@/lib/playback/loudness";
import type {
  PendingSwitch,
  PlaybackEngine,
  PlaybackEngineInput,
  Standby,
} from "@/lib/playback/playbackEngineTypes";
import { PlaybackRecovery } from "@/lib/playback/playbackRecovery";
import {
  createListeningTracker,
  historyThresholdFor,
  type ListeningTracker,
} from "@/lib/playback/playbackTelemetry";
import { registerStreamWorker } from "@/lib/serviceWorker";
import type { Track } from "@/lib/types";
import { useInvalidate } from "@/lib/useInvalidate";
import { useAutoQuality } from "./autoQuality";
import { useSettings } from "@/lib/useSettings";
import { useToast } from "@/lib/useToast";
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { useAudioEvents } from "./useAudioEvents";
import { useProgressiveRecovery } from "./useProgressiveRecovery";
import { useTransitionScheduler } from "./useTransitionScheduler";
import { queueEntryKey } from "./queueEntries";

export function usePlaybackEngine({
  currentTrack,
  nextTrack,
  crossfade,
  smartTransitions,
  normalizeVolume,
  repeat,
  isPlaying,
  setIsPlaying,
  volume,
  muted,
  onTrackEnded,
}: PlaybackEngineInput): PlaybackEngine {
  const { notify } = useToast();
  const t = useT();
  const settings = useSettings();
  const invalidate = useInvalidate();

  const primaryRef = useRef<HTMLAudioElement | null>(null);
  const secondaryRef = useRef<HTMLAudioElement | null>(null);
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const adaptiveRef = useRef<AdaptivePlayback | null>(null);

  const standbyRef = useRef<Standby | null>(null);
  const switchPendingRef = useRef<PendingSwitch | null>(null);
  const switchTimerRef = useRef<number | null>(null);
  const [crossfader] = useState(() => new Crossfade());

  const clearSwitchTimer = useCallback(() => {
    if (switchTimerRef.current === null) return;

    window.clearTimeout(switchTimerRef.current);
    switchTimerRef.current = null;
  }, []);

  useEffect(() => {
    audioRef.current ??= primaryRef.current;
  }, []);

  const spareAudio = useCallback(
    () => (audioRef.current === primaryRef.current ? secondaryRef.current : primaryRef.current),
    [],
  );

  const dropStandby = useCallback(() => {
    const standby = standbyRef.current;
    if (!standby) return;

    standbyRef.current = null;
    const audio = spareAudio();
    if (audio) silence(audio, standby.playback);
  }, [spareAudio]);

  const suspendStandby = useCallback(() => {
    const standby = standbyRef.current;
    if (standby && !standby.playback.suspendPreload()) dropStandby();
  }, [dropStandby]);

  const [position, setPosition] = useState(0);
  const [duration, setDuration] = useState(0);
  const [buffered, setBuffered] = useState(0);
  const [waiting, setWaiting] = useState(false);
  const [sourceRevision, setSourceRevision] = useState(0);

  const recordedRef = useRef<string | null>(null);

  const trackerRef = useRef<ListeningTracker | null>(null);
  const tracker = (trackerRef.current ??= createListeningTracker());
  const listeningEntry = useRef<string | undefined>(undefined);
  const beginListening = useCallback(
    (track: Track) => {
      listeningEntry.current = queueEntryKey(track);
      tracker.begin(track, true);
    },
    [tracker],
  );
  const skipCurrent = useCallback(() => tracker.finish("trackSkipped"), [tracker]);
  const interruptCurrent = useCallback(() => tracker.finish("interrupted"), [tracker]);
  useEffect(() => {
    const checkpoint = () => tracker.checkpoint();
    const hidden = () => {
      if (document.visibilityState === "hidden") checkpoint();
    };
    window.addEventListener("pagehide", checkpoint);
    document.addEventListener("visibilitychange", hidden);
    return () => {
      checkpoint();
      window.removeEventListener("pagehide", checkpoint);
      document.removeEventListener("visibilitychange", hidden);
    };
  }, [tracker]);

  const pendingSeekRef = useRef<number | null>(null);
  const positionRef = useRef(0);
  const retryTimerRef = useRef<number | null>(null);
  const waitingTimerRef = useRef<number | null>(null);
  const clearWaitingTimer = useCallback(() => {
    if (waitingTimerRef.current !== null) window.clearTimeout(waitingTimerRef.current);
    waitingTimerRef.current = null;
  }, []);

  const [recovery] = useState(() => new PlaybackRecovery());

  const failSource = useCallback(
    (resume: boolean): boolean => {
      const first = recovery.fail(audioRef.current?.dataset.trackId, resume);

      return first;
    },
    [recovery],
  );

  const recoverSource = useCallback((): boolean => {
    const resumed = recovery.recover();
    if (!resumed) return false;

    setSourceRevision((revision) => revision + 1);

    return resumed.resume;
  }, [recovery]);

  useEffect(() => {
    registerStreamWorker();

    const warm = () => warmUpHls();
    const idle = window.requestIdleCallback?.(warm, { timeout: 10_000 }) ?? null;
    window.addEventListener("pointerdown", warm, { once: true, passive: true });

    const wentOnline = () => {
      if (recoverSource()) setIsPlaying(true);
    };
    window.addEventListener("online", wentOnline);

    return () => {
      if (idle !== null) window.cancelIdleCallback?.(idle);
      window.removeEventListener("pointerdown", warm);
      window.removeEventListener("online", wentOnline);
    };
  }, [recoverSource, setIsPlaying]);

  const seek = useCallback(
    (seconds: number) => {
      const audio = audioRef.current;
      if (!audio) return;

      crossfader.finish();
      clearSwitchTimer();

      const clamped = Math.max(0, Math.min(seconds, audio.duration || seconds));
      tracker.reposition(clamped);
      audio.currentTime = clamped;
      setPosition(clamped);
      positionRef.current = clamped;
    },
    [crossfader, clearSwitchTimer, tracker],
  );

  const seekBy = useCallback(
    (deltaSeconds: number) => {
      const audio = audioRef.current;
      if (!audio) return;

      seek(audio.currentTime + deltaSeconds);
    },
    [seek],
  );

  const scrubRef = useRef<number | null>(null);
  const scrubTrackRef = useRef<string | undefined>(undefined);
  const trackId = currentTrack?.id;
  const resumeAfterScrub = useRef({ muted, isPlaying, trackId });
  useLayoutEffect(() => {
    resumeAfterScrub.current = { muted, isPlaying, trackId };
  });

  useLayoutEffect(() => {
    resetVinylScratch();
    scrubRef.current = null;
    scrubTrackRef.current = undefined;
    if (audioRef.current) audioRef.current.muted = resumeAfterScrub.current.muted;
  }, [trackId]);

  const reportPlayBlocked = useCallback(
    (playback: AdaptivePlayback) => {
      const intent = resumeAfterScrub.current;
      if (
        adaptiveRef.current !== playback ||
        !intent.isPlaying ||
        audioRef.current?.dataset.trackId !== intent.trackId
      )
        return;

      setIsPlaying(false);
      notify(t("player.autoplayBlocked"), "error");
    },
    [notify, setIsPlaying, t],
  );

  const scrubBy = useCallback(
    (deltaSeconds: number) => {
      const audio = audioRef.current;
      if (!audio) return;

      crossfader.finish();

      const from = scrubRef.current ?? audio.currentTime;
      scrubTrackRef.current ??= audio.dataset.trackId;
      const target = Math.max(0, Math.min(from + deltaSeconds, audio.duration || from));
      scrubRef.current = target;
      audio.muted = true;
      setPosition(target);
      positionRef.current = target;
    },
    [crossfader],
  );

  const holdScrub = useCallback(() => {
    const audio = audioRef.current;
    if (!audio) return;

    crossfader.finish();
    clearSwitchTimer();
    scrubRef.current ??= audio.currentTime;
    scrubTrackRef.current = audio.dataset.trackId;
    audio.pause();
  }, [crossfader, clearSwitchTimer]);

  const commitScrub = useCallback(() => {
    endVinylScratch();
    const target = scrubRef.current;
    if (target === null) return;

    scrubRef.current = null;
    const { muted, isPlaying } = resumeAfterScrub.current;
    const audio = audioRef.current;
    if (audio) audio.muted = muted;
    if (!audio || audio.dataset.trackId !== scrubTrackRef.current) return;
    scrubTrackRef.current = undefined;
    seek(target);
    if (isPlaying) adaptiveRef.current?.setPlaying(true);
  }, [seek]);

  const startQueue = useCallback(
    (track: Track, position = 0) => {
      tracker.finish("interrupted");
      switchPendingRef.current = null;
      pendingSeekRef.current = null;
      if (audioRef.current?.dataset.trackId === track.id) {
        recordedRef.current = null;
        beginListening(track);
        seek(position);
      } else {
        pendingSeekRef.current = position;
        positionRef.current = position;
        setPosition(position);
      }
    },
    [beginListening, seek, tracker],
  );

  const resetProgress = useCallback(() => setPosition(0), []);

  const playEntry = useCallback(
    (track: Track) => {
      // A repeat can leave both the active entry and the play intent unchanged.
      // Let the source effect handle other tracks, including preloaded transitions.
      const audio = audioRef.current;
      if (audio?.dataset.trackId === track.id) {
        startQueue(track);
        if (audio.paused) adaptiveRef.current?.setPlaying(true);
      } else {
        resetProgress();
      }
      setIsPlaying(true);
    },
    [resetProgress, setIsPlaying, startQueue],
  );

  const resumeAt = useCallback((trackId: string | undefined, seconds: number) => {
    if (trackId && audioRef.current?.dataset.trackId !== trackId) {
      pendingSeekRef.current = seconds;
    }

    setPosition(seconds);
    positionRef.current = seconds;
  }, []);

  const quality = settings.quality;
  const autoQuality = useAutoQuality();

  useEffect(() => {
    recovery.reset();
  }, [recovery, quality, autoQuality]);

  useEffect(() => {
    const retryQuality = () => {
      recovery.reset();
      setSourceRevision((revision) => revision + 1);
    };
    window.addEventListener("retry-stream-quality", retryQuality);
    return () => window.removeEventListener("retry-stream-quality", retryQuality);
  }, [recovery]);

  const reportLoadFailure = useCallback(
    (playback: AdaptivePlayback) => {
      if (adaptiveRef.current !== playback) return;
      const wantsPlay = resumeAfterScrub.current.isPlaying;
      if (failSource(wantsPlay)) notify(t("player.offlineWaiting"), "info");
      setWaiting(true);
      if (navigator.onLine && wantsPlay && retryTimerRef.current === null) {
        retryTimerRef.current = window.setTimeout(() => {
          retryTimerRef.current = null;
          setSourceRevision((revision) => revision + 1);
        }, 10_000);
      }
    },
    [failSource, notify, t],
  );

  const prepareNext = useCallback(
    (track: Track, startAt: number) => {
      if (crossfader.active) return;

      const forceAdaptive = autoQuality && recovery.forceAdaptive(quality, track.id);
      const sourceKey = sourceKeyOf(track, quality, forceAdaptive, sourceRevision, autoQuality);
      if (standbyRef.current?.sourceKey === sourceKey) {
        standbyRef.current.playback.resumePreload();
        return;
      }

      dropStandby();
      const audio = spareAudio();
      if (!audio) return;

      const playback = new AdaptivePlayback(audio, {
        onFatalError: () => {
          if (standbyRef.current === standby) dropStandby();
          else reportLoadFailure(playback);
        },
        onPlayBlocked: () => reportPlayBlocked(playback),
      });
      const standby: Standby = { trackId: track.id, sourceKey, playback, ready: false };
      standbyRef.current = standby;

      audio.preload = "auto";
      audio.dataset.trackId = track.id;
      audio.dataset.sourceKey = sourceKey;
      crossfader.setGain(audio, normalizationGain(track, normalizeVolume));

      void playback
        .load({
          trackId: track.id,
          mediaVersion: track.mediaVersion,
          quality,
          forceAdaptive,
          autoQuality,
          startAt,
          play: false,
        })
        .then(() => {
          standby.ready = true;
        })
        .catch(() => {
          if (standbyRef.current === standby) dropStandby();
        });
    },
    [
      crossfader,
      recovery,
      quality,
      autoQuality,
      sourceRevision,
      normalizeVolume,
      dropStandby,
      spareAudio,
      reportPlayBlocked,
      reportLoadFailure,
    ],
  );

  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;
    clearWaitingTimer();

    const fadeSeconds = switchPendingRef.current?.fade ?? 0;
    switchPendingRef.current = null;
    clearSwitchTimer();

    if (!currentTrack) {
      tracker.checkpoint();
      tracker.discard();
      listeningEntry.current = undefined;
      crossfader.finish();
      dropStandby();
      silence(audio, adaptiveRef.current);
      adaptiveRef.current = null;
      return;
    }

    // Keep this track's delivery stable; recovery of Original happens between tracks.
    const forceAdaptive =
      autoQuality &&
      (recovery.forceAdaptive(quality, currentTrack.id) ||
        audio.dataset.sourceKey ===
          sourceKeyOf(currentTrack, quality, true, sourceRevision, autoQuality));
    const sourceKey = sourceKeyOf(
      currentTrack,
      quality,
      forceAdaptive,
      sourceRevision,
      autoQuality,
    );
    if (audio.dataset.sourceKey === sourceKey) {
      if (listeningEntry.current !== queueEntryKey(currentTrack)) {
        tracker.finish("interrupted");
        beginListening(currentTrack);
        tracker.reposition(audio.currentTime);
        if (!audio.paused && audio.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA)
          tracker.activate();
      }
      return;
    }

    recovery.clearFailure();

    if (retryTimerRef.current !== null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }

    const standby = standbyRef.current;
    const incoming = spareAudio();

    if (standby?.ready && standby.sourceKey === sourceKey && incoming && !incoming.error) {
      const outgoingPlayback = adaptiveRef.current;

      standbyRef.current = null;
      audioRef.current = incoming;
      adaptiveRef.current = standby.playback;
      standby.playback.resumePreload();

      recordedRef.current = null;
      tracker.finish("interrupted");
      beginListening(currentTrack);
      tracker.reposition(incoming.currentTime);

      pendingSeekRef.current = null;
      positionRef.current = incoming.currentTime;
      setDuration(
        Number.isFinite(incoming.duration) ? incoming.duration : currentTrack.durationSeconds,
      );
      const ranges = incoming.buffered;
      setBuffered(ranges.length > 0 ? ranges.end(ranges.length - 1) : 0);
      recovery.loaded(currentTrack.id);

      if (fadeSeconds > 0 && isPlaying) {
        crossfader.start(audio, incoming, fadeSeconds, () => silence(audio, outgoingPlayback));
      } else {
        silence(audio, outgoingPlayback);
        incoming.volume = crossfader.levelFor(incoming);
      }
      return;
    }

    crossfader.finish();
    dropStandby();

    const staysOnSameTrack = audio.dataset.trackId === currentTrack.id;

    if (staysOnSameTrack) {
      pendingSeekRef.current ??= audio.currentTime || positionRef.current;
    } else {
      recordedRef.current = null;

      tracker.finish("interrupted");
      beginListening(currentTrack);
    }

    const startAt = staysOnSameTrack
      ? (pendingSeekRef.current ?? (audio.currentTime || positionRef.current))
      : (pendingSeekRef.current ?? 0);
    tracker.reposition(startAt);
    pendingSeekRef.current = null;

    audio.dataset.trackId = currentTrack.id;
    audio.dataset.sourceKey = sourceKey;
    positionRef.current = startAt;
    setDuration(currentTrack.durationSeconds || 0);

    adaptiveRef.current?.destroy();
    const playback = new AdaptivePlayback(audio, {
      onFatalError: () => reportLoadFailure(playback),
      onPlayBlocked: () => reportPlayBlocked(playback),
    });
    adaptiveRef.current = playback;

    void playback
      .load({
        trackId: currentTrack.id,
        mediaVersion: currentTrack.mediaVersion,
        quality,
        forceAdaptive,
        autoQuality,
        startAt,
        play: isPlaying,
      })
      .then(() => {
        if (adaptiveRef.current === playback) recovery.loaded(currentTrack.id);
      })
      .catch(() => {
        reportLoadFailure(playback);
      });
  }, [
    currentTrack,
    beginListening,
    quality,
    autoQuality,
    sourceRevision,
    isPlaying,
    tracker,
    recovery,
    reportLoadFailure,
    reportPlayBlocked,
    crossfader,
    dropStandby,
    spareAudio,
    clearSwitchTimer,
    clearWaitingTimer,
  ]);

  useEffect(() => {
    const standby = standbyRef.current;
    if (standby && standby.trackId !== nextTrack?.id) dropStandby();
  }, [nextTrack, dropStandby]);

  useEffect(() => {
    const primary = primaryRef.current;
    const secondary = secondaryRef.current;
    return () => {
      resetVinylScratch();
      primary?.pause();
      secondary?.pause();
      if (retryTimerRef.current !== null) window.clearTimeout(retryTimerRef.current);
      if (switchTimerRef.current !== null) window.clearTimeout(switchTimerRef.current);
      clearWaitingTimer();
      crossfader.finish();
      standbyRef.current?.playback.destroy();
      adaptiveRef.current?.destroy();
    };
  }, [crossfader, clearWaitingTimer]);

  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;

    if (!isPlaying) endVinylScratch();

    adaptiveRef.current?.setPlaying(isPlaying);
    recovery.setIntent(isPlaying);
    if (!isPlaying && retryTimerRef.current !== null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }

    if (isPlaying && audio.dataset.sourceLoading !== "true") {
      crossfader.resume();
    } else {
      tracker.checkpoint();
      crossfader.pause();
    }
  }, [isPlaying, currentTrack, crossfader, recovery, tracker]);

  useEffect(() => {
    endVinylScratch();
    crossfader.setLevel(volume);

    for (const audio of [primaryRef.current, secondaryRef.current]) {
      if (audio) audio.muted = muted;
    }

    if (!crossfader.active && audioRef.current) {
      audioRef.current.volume = crossfader.levelFor(audioRef.current);
    }
  }, [volume, muted, crossfader]);

  useEffect(() => {
    const audio = audioRef.current;
    if (!audio) return;

    crossfader.setGain(audio, normalizationGain(currentTrack, normalizeVolume));
    if (!crossfader.active) audio.volume = crossfader.levelFor(audio);
  }, [currentTrack, normalizeVolume, crossfader]);

  const checkTransitionRef = useTransitionScheduler({
    audioRef,
    currentTrack,
    nextTrack,
    crossfade,
    smartTransitions,
    repeat,
    switchPendingRef,
    crossfader,
    scrubRef,
    prepareNext,
    suspendStandby,
    switchTimerRef,
    standbyRef,
    spareAudio,
    clearSwitchTimer,
    tracker,
    onTrackEnded,
  });

  const handleTimeUpdate = useCallback(() => {
    const audio = audioRef.current;
    if (!audio) return;

    const at = audio.currentTime;
    if (audio.paused || audio.seeking) tracker.reposition(at);
    else tracker.accumulate(at);
    crossfader.tick();
    if (!audio.paused && audio.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA) setWaiting(false);
    if (scrubRef.current !== null) return;

    setPosition(at);
    positionRef.current = at;

    const track = currentTrack;
    if (!track) return;

    const listened = tracker.listenedSeconds();
    if (
      recordedRef.current !== track.id &&
      listened >= historyThresholdFor(track.durationSeconds)
    ) {
      recordedRef.current = track.id;

      void api
        .recordPlay(track.id, Math.floor(at), listened)
        .then(() => invalidate("history"))
        .catch(() => {});
    }

    checkTransitionRef.current();
  }, [tracker, crossfader, currentTrack, checkTransitionRef, invalidate]);

  const handleProgress = useCallback(() => {
    const audio = audioRef.current;
    if (!audio) return;

    const ranges = audio.buffered;
    setBuffered(ranges.length > 0 ? ranges.end(ranges.length - 1) : 0);
    checkTransitionRef.current();
  }, [checkTransitionRef]);

  const handleEnded = useCallback(() => {
    if (switchPendingRef.current?.from === audioRef.current) return;

    tracker.finish("trackCompleted");

    if (repeat === "one") {
      seek(0);

      if (currentTrack) beginListening(currentTrack);

      adaptiveRef.current?.setPlaying(true);
      return;
    }

    onTrackEnded();
  }, [beginListening, onTrackEnded, repeat, tracker, currentTrack, seek]);

  const { handleError, handleWaiting } = useProgressiveRecovery({
    audioRef,
    adaptiveRef,
    currentTrack,
    isPlaying,
    quality,
    autoQuality,
    positionRef,
    pendingSeekRef,
    recovery,
    failSource,
    setWaiting,
    setSourceRevision,
    retryTimerRef,
    waitingTimerRef,
    resumeAfterScrub,
    tracker,
    onTrackEnded,
  });

  const getPosition = useCallback(() => audioRef.current?.currentTime ?? positionRef.current, []);

  const getDuration = useCallback(() => {
    const decoded = audioRef.current?.duration;
    return decoded !== undefined && Number.isFinite(decoded) ? decoded : 0;
  }, []);

  const trackedPosition = useCallback(() => positionRef.current, []);

  const audioProps = useAudioEvents({
    audioRef,
    currentTrackId: trackId,
    isPlaying,
    scrubRef,
    tracker,
    recovery,
    handleTimeUpdate,
    handleProgress,
    setDuration,
    setWaiting,
    handleEnded,
    handleError,
    handleWaiting,
    setIsPlaying,
    clearWaitingTimer,
  });

  return {
    audioRefs: [primaryRef, secondaryRef],
    audioProps,
    position,
    duration,
    buffered,
    buffering: waiting && isPlaying,
    getPosition,
    getDuration,
    trackedPosition,
    seek,
    seekBy,
    scrubBy,
    holdScrub,
    commitScrub,
    recoverSource,
    startQueue,
    playEntry,
    skipCurrent,
    interruptCurrent,
    resetProgress,
    resumeAt,
  };
}
