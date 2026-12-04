// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useRecommendations } from "@/lib/useRecommendations";
import { useQuery } from "@tanstack/react-query";
import { AudioLinesIcon, ChevronRightIcon } from "lucide-react";
import Link from "next/link";
import { monthName } from "@/lib/recap";
import { queries } from "@/lib/queries";
import { useFormat } from "@/lib/useFormat";
import { useI18n } from "@/contexts/I18nContext";
import { TrackCover } from "@/components/Cover";

function EnabledRecapBanner() {
  const { locale, t } = useI18n();
  const format = useFormat();
  const recap = useQuery(queries.recap());

  if (!recap.data) return null;

  const { year, month, listenedSeconds, topTracks } = recap.data;
  const cover = topTracks.find(({ track }) => track.hasCover)?.track;

  return (
    <Link href="/recap" className="recap-banner">
      <span className="recap-banner-record" aria-hidden="true">
        <span>{cover ? <TrackCover track={cover} /> : <AudioLinesIcon size={16} />}</span>
      </span>
      <span className="flex min-w-0 flex-1 flex-col gap-1">
        <span className="font-display text-xl leading-tight max-sm:text-base">
          {t("recap.banner", { month: monthName(year, month, locale) })}
        </span>
        <span className="text-sm font-medium">
          {t("recap.bannerNote", { duration: format.totalDuration(listenedSeconds) })}
        </span>
      </span>
      <ChevronRightIcon className="size-5 shrink-0" aria-hidden="true" />
    </Link>
  );
}

export function RecapBanner() {
  const enabled = useRecommendations();
  return enabled ? <EnabledRecapBanner /> : null;
}
