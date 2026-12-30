// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQuery } from "@tanstack/react-query";
import { useRouter } from "next/navigation";
import { useEffect, useState } from "react";
import { Story, type Slide } from "@/components/recap/Story";
import { queries } from "@/lib/queries";
import { busiestDay, capitalize, dominantDaypart, monthName } from "@/lib/recap";
import type { Recap } from "@/lib/types";
import { useI18n, useT } from "@/contexts/I18nContext";
import { Loading } from "@/components/Loading";
import {
  BusiestDay,
  Discoveries,
  Hours,
  Intro,
  OnRepeat,
  Sound,
  Summary,
  Time,
  TopArtist,
  TopTrack,
} from "@/components/recap/slides";

export default function RecapPage() {
  const router = useRouter();
  const recap = useQuery(queries.recap());
  const missing = recap.isError || recap.data === null;

  useEffect(() => {
    if (missing && !recap.data) router.replace("/");
  }, [missing, recap.data, router]);

  if (recap.data) {
    return (
      <MonthlyStory
        key={`${recap.data.year}-${recap.data.month}`}
        recap={recap.data}
        onClose={() => router.push("/")}
      />
    );
  }

  return (
    <div className="recap-stage grid place-items-center">
      <Loading />
    </div>
  );
}

function MonthlyStory({ recap, onClose }: { recap: Recap; onClose: () => void }) {
  const { locale, t } = useI18n();
  const month = capitalize(monthName(recap.year, recap.month, locale));
  const [repeatId] = useState(
    () => recap.topTracks.find(({ track, plays }) => !track.isFavorite && plays >= 3)?.track.id,
  );
  const slides = useSlides(recap, month, repeatId);
  return (
    <Story
      title={t("recap.title")}
      date={
        <>
          {month} <span>{recap.year}</span>
        </>
      }
      slides={slides}
      onClose={onClose}
    />
  );
}

function useSlides(recap: Recap, month: string, repeatId: string | undefined): Slide[] {
  const t = useT();
  const peak = busiestDay(recap.daySeconds);
  const hours = dominantDaypart(recap.hourSeconds);
  const repeat = recap.topTracks.find(({ track }) => track.id === repeatId);
  const slides: Slide[] = [
    {
      key: "intro",
      label: t("recap.chapter.intro"),
      seconds: 7,
      body: <Intro recap={recap} month={month} />,
    },
    { key: "time", label: t("recap.chapter.time"), body: <Time recap={recap} /> },
  ];

  if (recap.topArtists.length)
    slides.push({
      key: "artist",
      label: t("recap.artist.eyebrow"),
      seconds: 12,
      body: <TopArtist recap={recap} />,
    });
  if (recap.topTracks.length)
    slides.push({
      key: "track",
      label: t("recap.track.eyebrow"),
      seconds: 12,
      body: <TopTrack recap={recap} />,
    });
  if (repeat)
    slides.push({ key: "repeat", label: t("recap.repeat.title"), body: <OnRepeat {...repeat} /> });
  if (peak)
    slides.push({
      key: "day",
      label: t("recap.day.eyebrow"),
      body: <BusiestDay recap={recap} peak={peak} />,
    });
  if (hours)
    slides.push({
      key: "hours",
      label: t("recap.hours.eyebrow"),
      body: <Hours hourSeconds={recap.hourSeconds} {...hours} />,
    });
  if (recap.soundOfMonth)
    slides.push({
      key: "sound",
      label: t("recap.sound.eyebrow"),
      body: <Sound track={recap.soundOfMonth} />,
    });
  if (recap.newArtists != null)
    slides.push({
      key: "discoveries",
      label: t("recap.discoveries.eyebrow"),
      body: <Discoveries count={recap.newArtists} picks={recap.newArtistPicks} />,
    });

  slides.push({
    key: "summary",
    label: t("recap.chapter.summary"),
    body: <Summary recap={recap} month={month} />,
  });
  return slides;
}
