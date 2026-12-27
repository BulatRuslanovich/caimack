// SPDX-License-Identifier: AGPL-3.0-only

import { useCallback, useMemo, useState } from "react";
import type { PersistedPlayer } from "./usePlayerStorage";

export function usePlaybackPreferences() {
  const [volume, setVolumeState] = useState(1);
  const [muted, setMuted] = useState(false);
  const [crossfade, setCrossfade] = useState(0);
  const [smartTransitions, setSmartTransitions] = useState(true);
  const [normalizeVolume, setNormalizeVolume] = useState(false);
  const [autoplay, setAutoplay] = useState(true);
  const restorePreferences = useCallback((saved: PersistedPlayer) => {
    setVolumeState(saved.volume);
    setMuted(saved.muted);
    setCrossfade(saved.crossfade);
    setSmartTransitions(saved.smartTransitions);
    setNormalizeVolume(saved.normalizeVolume);
    setAutoplay(saved.autoplay);
  }, []);

  const preferences = useMemo(
    () => ({ volume, muted, crossfade, smartTransitions, normalizeVolume, autoplay }),
    [volume, muted, crossfade, smartTransitions, normalizeVolume, autoplay],
  );

  const preferenceActions = useMemo(
    () => ({
      setVolume(next: number) {
        const clamped = Math.max(0, Math.min(1, next));
        setVolumeState(clamped);
        if (clamped > 0) setMuted(false);
      },
      toggleMute: () => setMuted((value) => !value),
      setCrossfade,
      setSmartTransitions,
      setNormalizeVolume,
      setAutoplay,
    }),
    [],
  );

  return { preferences, preferenceActions, restorePreferences };
}
