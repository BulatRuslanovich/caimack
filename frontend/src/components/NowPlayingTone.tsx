// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useEffect } from "react";
import { trackCoverUrl } from "@/lib/media";
import { setCoverPaletteTone } from "@/lib/theme";
import { toneStyle, useCoverTone } from "@/lib/useCoverTone";
import { usePlayerState } from "@/contexts/PlayerContext";
import { useActiveBook } from "@/contexts/AudiobookContext";
import { useAudiobookArtwork } from "./audiobooks/AudiobookViews";

export function NowPlayingTone() {
  const { currentTrack } = usePlayerState();
  const book = useActiveBook();
  const bookArt = useAudiobookArtwork(book);
  const cover = book ? bookArt : currentTrack ? trackCoverUrl(currentTrack, "thumb") : null;
  const tone = useCoverTone(cover);
  const paletteTone = useCoverTone(cover, "player");

  useEffect(() => {
    if (paletteTone !== undefined) setCoverPaletteTone(paletteTone);
  }, [paletteTone]);

  useEffect(() => () => setCoverPaletteTone(null), []);

  useEffect(() => {
    if (tone === undefined) return;

    const root = document.documentElement;
    for (const [name, value] of Object.entries(toneStyle(tone))) {
      root.style.setProperty(name, String(value));
    }
  }, [tone]);

  return null;
}
