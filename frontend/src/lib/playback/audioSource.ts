// SPDX-License-Identifier: AGPL-3.0-only

import type { AdaptivePlayback } from "@/lib/playback/adaptivePlayback";
import type { AudioQuality, Track } from "@/lib/types";

export function bufferedAhead(audio: Pick<HTMLMediaElement, "buffered" | "currentTime">): number {
  for (let index = 0; index < audio.buffered.length; index++) {
    if (
      audio.buffered.start(index) <= audio.currentTime &&
      audio.buffered.end(index) >= audio.currentTime
    ) {
      return audio.buffered.end(index) - audio.currentTime;
    }
  }
  return 0;
}

export function sourceKeyOf(
  track: Pick<Track, "id" | "mediaVersion">,
  quality: AudioQuality,
  forceAdaptive: boolean,
  revision: number,
  autoQuality = true,
): string {
  return `${track.id}:${track.mediaVersion ?? "current"}:${quality}:${forceAdaptive ? "adaptive" : "direct"}:${revision}${autoQuality ? "" : ":fixed"}`;
}

export function silence(audio: HTMLAudioElement, playback: AdaptivePlayback | null): void {
  playback?.destroy();
  audio.pause();
  audio.removeAttribute("src");
  audio.load();

  delete audio.dataset.trackId;
  delete audio.dataset.sourceKey;
  delete audio.dataset.sourceLoading;
  delete audio.dataset.playbackMode;
  delete audio.dataset.streamKbps;
  delete audio.dataset.streamReduced;
}
