// SPDX-License-Identifier: AGPL-3.0-only

import type { Track, YearSong, YearStory } from "./types";

// The time tiebreaker determines the order, but the quiz asks only about play counts.
export function yearQuiz(songs: YearSong[], answer?: string) {
  const winners = songs.filter((song) => song.plays === songs[0].plays);
  const hit = winners.find(({ track }) => track.id === answer) ?? winners[0];
  const choices = songs
    .slice(0, Math.max(4, winners.length))
    .sort((a, b) => a.track.id.slice(-2).localeCompare(b.track.id.slice(-2)));
  return { winners, hit, choices, playable: choices.length >= 4 };
}

// Prefer distinct songs across the whole story, including every sleeve in the stack.
export function yearPreviews(
  story: YearStory,
  playlist: Track[],
  answer?: string,
  playable: (id: string) => boolean = () => true,
) {
  const { topTracks, firstTrack, topArtists, topAlbums } = story;
  const quiz = yearQuiz(topTracks, answer);
  const ids = new Set<string>();
  const songs = new Set<string>();
  const reserve = (track: Track) => {
    if (ids.has(track.id)) return false;
    ids.add(track.id);
    const key = JSON.stringify([
      track.artistName.trim().toLowerCase(),
      track.title.trim().toLowerCase(),
    ]);
    if (songs.has(key)) return false;
    songs.add(key);
    return true;
  };
  const winner = quiz.hit.track;
  reserve(winner);
  const asking = quiz.playable && !answer;
  const tied = quiz.playable
    ? quiz.winners
        .map(({ track }) => track)
        .filter(reserve)
        .filter(({ id }) => playable(id))
    : [];
  const firstPlay = playable(firstTrack.id) && reserve(firstTrack) ? firstTrack : undefined;

  // The mix may arrive mid-story. Append it after the tracks already in the recap.
  const pool = [
    ...topTracks.map(({ track }) => track),
    ...topArtists.map(({ topTrack }) => topTrack),
    ...topAlbums.map(({ track }) => track),
    ...playlist,
  ].filter((track) => playable(track.id) && reserve(track));
  // Cycle through a short history or partial download without giving away the quiz.
  const safe = firstPlay ? [...pool, firstPlay] : [...pool];
  const rotation = [...safe];
  if (!asking) {
    if (playable(winner.id)) rotation.push(winner);
    rotation.push(...tied);
  }
  let repeats = quiz.playable && safe.length ? safe : rotation;
  let cursor = 0;
  function take(matches: (track: Track) => boolean = () => true) {
    const index = pool.findIndex(matches);
    return index < 0 ? undefined : pool.splice(index, 1)[0];
  }
  const background = () =>
    take() ?? (repeats.length ? repeats[cursor++ % repeats.length] : undefined);

  const opening = background();
  const sleeves = topAlbums.map((item) =>
    take((track) => track.albumId === item.album.id || track.id === item.track.id),
  );
  const artist = topArtists[0];
  const artistSong =
    artist &&
    take(
      (track) =>
        track.artistId === artist.artist.id ||
        track.id === artist.topTrack.id ||
        !!track.artists?.some(({ id }) => id === artist.artist.id),
    );
  const first = firstPlay ?? background();
  const minutes = background();
  const scale = background();
  if (!asking) pool.push(...tied);
  const hit = asking ? undefined : playable(winner.id) ? winner : background();
  repeats = rotation;
  cursor = 0;
  const ranking = topTracks.length > 1 ? background() : undefined;
  const race =
    topArtists.length > 1
      ? (take(({ id }) => id === topArtists[1].topTrack.id) ?? background())
      : undefined;
  const performer = artist ? (artistSong ?? background()) : undefined;
  const records = sleeves.map((song) => song ?? background());
  const era = story.decade || story.topGenres.length ? background() : undefined;
  const calendar = background();
  const galaxy = story.galaxy.length ? background() : undefined;
  const finale = background();
  // Allocate last so answering the question doesn't reshuffle later slides.
  const question = asking
    ? (take(({ id }) => !quiz.choices.some(({ track }) => track.id === id)) ?? background())
    : undefined;
  return {
    quiz,
    question,
    hit,
    first,
    records,
    performer,
    opening,
    ranking,
    race,
    minutes,
    scale,
    era,
    calendar,
    galaxy,
    finale,
  };
}

// Interpolate the same smooth fade as the Android renderer on the audio clock.
export function schedulePreviewGain(
  gain: AudioParam,
  now: number,
  elapsed: number,
  duration: number,
) {
  gain.cancelScheduledValues(0);
  gain.value = 0;
  const remaining = duration - elapsed;
  if (remaining <= 0) return;
  const steps = Math.ceil(remaining * 100);
  const curve = Float32Array.from({ length: steps + 1 }, (_, i) => {
    const time = elapsed + (remaining * i) / steps;
    const t = Math.max(0, Math.min(1, time / 0.65, (duration - time) / 1.2));
    return 0.68 * t * t * (3 - 2 * t);
  });
  gain.setValueCurveAtTime(curve, now, remaining);
}

// The galaxy spins around Y. Prefer different heights so the names stay apart through the turn.
export function galaxyLabels(stars: YearStory["galaxy"]): number[] {
  const labels: number[] = [];
  for (const spacing of [0.2, 0]) {
    for (const [index, star] of stars.entries()) {
      if (!star.artist.trim()) continue;
      if (
        labels.some(
          (i) =>
            stars[i].artist === star.artist ||
            Math.abs(stars[i].position[1] - star.position[1]) < spacing,
        )
      )
        continue;
      labels.push(index);
      if (labels.length === 3) return labels;
    }
  }
  return labels;
}

export type Daypart = "morning" | "day" | "evening" | "night";

export function daypartOf(hour: number): Daypart {
  if (hour >= 5 && hour < 11) return "morning";
  if (hour >= 11 && hour < 17) return "day";
  if (hour >= 17 && hour < 23) return "evening";
  return "night";
}

export const DAYPART_HOURS: Record<Daypart, [number, number]> = {
  morning: [5, 11],
  day: [11, 17],
  evening: [17, 23],
  night: [23, 5],
};

export function dominantDaypart(hourSeconds: number[]): { daypart: Daypart; share: number } | null {
  const totals: Record<Daypart, number> = { morning: 0, day: 0, evening: 0, night: 0 };
  hourSeconds.forEach((seconds, hour) => (totals[daypartOf(hour)] += seconds));

  const total = hourSeconds.reduce((sum, seconds) => sum + seconds, 0);
  if (total === 0) return null;

  const [daypart, seconds] = Object.entries(totals).sort((a, b) => b[1] - a[1])[0];
  return { daypart: daypart as Daypart, share: seconds / total };
}

export function busiestDay(daySeconds: number[]): { day: number; seconds: number } | null {
  let best: { day: number; seconds: number } | null = null;

  daySeconds.forEach((seconds, index) => {
    if (seconds > 0 && (!best || seconds > best.seconds)) best = { day: index + 1, seconds };
  });

  return best;
}

export function leadingBlanks(year: number, month: number): number {
  return (new Date(year, month - 1, 1).getDay() + 6) % 7;
}

export function intensity(seconds: number, max: number): number {
  return max > 0 && seconds > 0 ? Math.sqrt(seconds / max) : 0;
}

export function monthName(year: number, month: number, locale: string): string {
  return new Date(year, month - 1, 1).toLocaleDateString(locale, { month: "long" });
}

export function capitalize(text: string): string {
  return text.charAt(0).toUpperCase() + text.slice(1);
}
