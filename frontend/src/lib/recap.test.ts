// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import {
  busiestDay,
  daypartOf,
  dominantDaypart,
  galaxyLabels,
  intensity,
  leadingBlanks,
  schedulePreviewGain,
  yearPreviews,
  yearQuiz,
} from "./recap";
import type { Track, YearSong, YearStory } from "./types";

describe("recap", () => {
  it("uses each song once, even across artist, hit, album flips and duplicate releases", () => {
    const tracks = Array.from(
      { length: 25 },
      (_, i) =>
        ({
          id: String(i),
          title: "Song " + i,
          artistId: "a",
          artistName: "Artist",
          albumId: String(i % 2),
        }) as Track,
    );
    const date = "2026-03-16";
    const story: YearStory = {
      year: 2026,
      fromDate: date,
      toDate: date,
      firstDate: date,
      listenedSeconds: 900,
      distinctTracks: 25,
      distinctArtists: 2,
      distinctGenres: 0,
      daySeconds: [900],
      busiestDay: date,
      streak: 1,
      listeningAge: null,
      firstTrack: tracks[1],
      topTracks: tracks.slice(0, 5).map((track, i) => ({ track, plays: 50 - i, firstDate: date })),
      topAlbums: tracks.slice(0, 2).map((track) => ({
        track,
        plays: 60,
        album: { ...track, id: track.albumId!, trackCount: 12 },
      })),
      topArtists: tracks.slice(0, 2).map((topTrack) => ({
        topTrack,
        days: 1,
        monthSeconds: [],
        listenedSeconds: 400,
        artist: {
          id: topTrack.artistId,
          name: topTrack.artistName,
          albumCount: 2,
          trackCount: 25,
          hasImage: false,
        },
      })),
      decade: 2020,
      galaxy: [{ plays: 1, position: [0, 0, 0], months: 1, artist: "Artist", favorite: false }],
      topGenres: [],
    };
    const copy = { ...tracks[0], id: "copy", title: " SONG 0 " };
    const clips = (p: ReturnType<typeof yearPreviews>) =>
      [
        p.opening,
        p.first,
        p.minutes,
        p.scale,
        p.question,
        p.hit,
        p.ranking,
        p.race,
        p.performer,
        ...p.records,
        p.era,
        p.calendar,
        p.galaxy,
        p.finale,
      ].filter((track): track is Track => !!track);
    const plan = yearPreviews(story, [copy, ...tracks], "0");
    const played = clips(plan);
    expect(played).toHaveLength(14);
    expect(new Set(played.map((t) => t.id)).size).toBe(14);
    expect(played).not.toContain(copy);
    expect(plan.first).toBe(tracks[1]);
    expect(plan.hit).toBe(tracks[0]);
    expect(plan.records.map((t) => t?.albumId)).toEqual(["0", "1"]);
    expect(yearPreviews(story, []).opening).toBe(plan.opening);
    const asking = yearPreviews(story, tracks);
    expect(clips(asking)).toHaveLength(14);
    expect(played).not.toContain(asking.question);
    expect(asking.quiz.choices.map(({ track }) => track)).not.toContain(asking.question);
    expect(clips(asking).slice(5)).toEqual(played.slice(5));

    // Even when the first play was also the hit, use only safe downloads until the reveal.
    const partial = { ...story, firstTrack: tracks[0] };
    const available = (id: string) => id === "0" || id === "2";
    expect(clips(yearPreviews(partial, tracks, undefined, available))).toEqual(
      Array(14).fill(tracks[2]),
    );
    const offline = yearPreviews(partial, tracks, "0", available);
    expect(clips(offline)).toHaveLength(14);
    expect(clips(offline).every((track) => available(track.id))).toBe(true);
    expect(offline.hit).toBe(tracks[0]);
    expect(clips(yearPreviews(story, tracks, "0", () => false))).toEqual([]);
    const single = yearPreviews(
      { ...partial, topTracks: story.topTracks.slice(0, 1) },
      [],
      undefined,
      (id) => id === "0",
    );
    expect(single.opening).toBe(tracks[0]);
    expect(single.finale).toBe(tracks[0]);

    const tied = { ...story, topTracks: story.topTracks.map((song) => ({ ...song, plays: 10 })) };
    expect(yearPreviews(tied, tracks).hit).toBeUndefined();
    for (const { track } of tied.topTracks) {
      const result = yearPreviews(tied, tracks, track.id);
      expect(result.hit).toBe(track);
      expect(clips(result).filter((t) => t.id === track.id)).toHaveLength(1);
      expect(result.opening).toBe(yearPreviews(tied, tracks).opening);
    }
  });

  it("accepts every tied first place and expands the selected winner", () => {
    const songs = [62, 62, 51, 40, 35].map(
      (plays, i) => ({ track: { id: String(i) }, plays }) as YearSong,
    );
    const quiz = yearQuiz(songs, "1");
    expect(quiz.winners).toEqual(songs.slice(0, 2));
    expect(quiz.hit).toBe(songs[1]);
    expect(quiz.choices).toHaveLength(4);
    expect(yearQuiz(songs, "3").hit).toBe(songs[0]);
    expect(yearQuiz(songs.slice(0, 3)).playable).toBe(false);
    const tied = songs.map((song) => ({ ...song, plays: 62 }));
    expect(yearQuiz(tied).choices).toHaveLength(5);
    expect(yearQuiz(tied, "4").hit).toBe(tied[4]);
  });

  it("schedules a continuous clip fade and resumes at the current gain after buffering", () => {
    let curve = new Float32Array();
    let duration = 0;
    const gain = {
      cancelScheduledValues() {},
      setValueCurveAtTime(values: Float32Array<ArrayBuffer>, _now: number, seconds: number) {
        curve = values;
        duration = seconds;
      },
    } as unknown as AudioParam;
    schedulePreviewGain(gain, 1, 0, 7);
    expect(duration).toBe(7);
    expect(curve[0]).toBe(0);
    expect(curve[65]).toBeCloseTo(0.68);
    expect(curve.at(-1)).toBeCloseTo(0);
    const beforePause = curve[25];
    schedulePreviewGain(gain, 5, 0.25, 7);
    expect(duration).toBe(6.75);
    expect(curve[0]).toBe(beforePause);
    schedulePreviewGain(gain, 20, 6.4, 7);
    expect(curve[0]).toBeCloseTo(0.34);
    expect(curve.at(-1)).toBeCloseTo(0);
  });

  it("keeps a single anchor per artist across months and favors separated stars", () => {
    const star = (artist: string, y: number, months: number): YearStory["galaxy"][number] => ({
      artist,
      position: [0.5, y, 0.5],
      months,
      plays: 1,
      favorite: false,
    });
    const stars = [
      star("A", 0.5, 1),
      star("A", 0.8, 2),
      star("B", 0.51, 2),
      star("C", 0.8, 1),
      star("D", 0.15, 2),
      star("E", 0.4, 4),
    ];
    expect(galaxyLabels(stars)).toEqual([0, 3, 4]);
    expect(galaxyLabels(stars.slice(0, 4))).toEqual([0, 3, 2]);
    expect(galaxyLabels(stars.slice(0, 2))).toEqual([0]);
  });

  it("splits the day into four parts", () => {
    expect([4, 5, 10, 11, 16, 17, 22, 23].map(daypartOf)).toEqual([
      "night",
      "morning",
      "morning",
      "day",
      "day",
      "evening",
      "evening",
      "night",
    ]);
  });

  it("finds when most of the listening happened", () => {
    const hours = Array<number>(24).fill(0);
    hours[8] = 600;
    hours[21] = 400;
    hours[22] = 400;

    expect(dominantDaypart(hours)?.daypart).toBe("evening");
    expect(dominantDaypart(Array<number>(24).fill(0))).toBeNull();
  });

  it("picks the earliest of equally busy days", () => {
    expect(busiestDay([0, 300, 900, 900])).toEqual({ day: 3, seconds: 900 });
    expect(busiestDay([0, 0])).toBeNull();
  });

  it("starts weeks on Monday", () => {
    expect(leadingBlanks(2026, 9)).toBe(1);
    expect(leadingBlanks(2026, 2)).toBe(6);
  });

  it("lifts quiet days without flattening the busiest", () => {
    expect(intensity(0, 100)).toBe(0);
    expect(intensity(100, 100)).toBe(1);
    expect(intensity(25, 100)).toBe(0.5);
  });

  it("tells what share of the music fell into a part of the day", () => {
    const hours = Array<number>(24).fill(0);
    hours[23] = 300;
    hours[2] = 300;
    hours[12] = 400;

    expect(dominantDaypart(hours)).toEqual({ daypart: "night", share: 0.6 });
  });
});
