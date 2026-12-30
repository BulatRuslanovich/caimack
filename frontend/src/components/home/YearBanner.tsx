// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useQuery } from "@tanstack/react-query";
import { ArrowUpRightIcon, ChevronRightIcon } from "lucide-react";
import { PrefetchLink } from "@/components/PrefetchLink";
import { useT } from "@/contexts/I18nContext";
import { queries } from "@/lib/queries";
import { Cover } from "@/components/Cover";
import { YearArt } from "@/components/recap/YearArt";

export function YearBanner() {
  const t = useT();
  const { data } = useQuery(queries.yearRecap());
  if (!data || (!data.story && !data.playlists.length)) return null;

  return (
    <section className="year-banner" aria-label={t("year.title")}>
      {data.story && (
        <PrefetchLink cachedPage href="/year" className="year-invite">
          <YearArt />
          <span>
            <strong>{t("year.intro", { year: String(data.story.year) })}</strong>
            <span>
              {t("year.start")} <ArrowUpRightIcon size={16} aria-hidden />
            </span>
          </span>
          <b className="year-chrome" aria-hidden>
            {data.story.year}
          </b>
        </PrefetchLink>
      )}
      <div className="year-archive" aria-label={t("year.archive")}>
        {data.playlists.map(({ id, year, hasCover, trackCount }) => (
          <PrefetchLink cachedPage href={`/playlists/${id}`} key={id}>
            <Cover playlistId={id} hasCover={hasCover} size={64} name={String(year)} />
            <span>
              <strong>{t("year.playlist", { year: String(year) })}</strong>
              {t("count.tracks", { count: trackCount })}
            </span>
            <ChevronRightIcon size={18} aria-hidden />
          </PrefetchLink>
        ))}
      </div>
    </section>
  );
}
