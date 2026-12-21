// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQuery } from "@tanstack/react-query";
import { HeadphonesIcon, RefreshCwIcon } from "lucide-react";
import { useState } from "react";
import Link from "next/link";
import { queries } from "@/lib/queries";
import type { ExactRadioStats, RadioMode } from "@/lib/types";
import { useFormat } from "@/lib/useFormat";
import { useI18n, useT } from "@/contexts/I18nContext";
import { Query } from "@/components/Query";
import { Button } from "@/components/ui/button";
import { ToggleGroup, ToggleGroupButton } from "@/components/ui/toggle-group";
import { TasteRules } from "./TasteRules";

const PERIODS = [7, 30, 90];
const percent = (part: number, whole: number) =>
  whole > 0 ? Math.round((part / whole) * 100) : null;
const percentLabel = (part: number, whole: number) => {
  const value = percent(part, whole);
  return value === null ? "—" : `${value}%`;
};

export function RecommendationStats() {
  const t = useT();
  const [days, setDays] = useState(30);
  const stats = useQuery({ ...queries.recommendationStats(days), refetchInterval: 30 * 60_000 });
  return (
    <div className="recommendation-report">
      <header className="rec-heading">
        <div>
          <h2>{t("stats.title")}</h2>
          <p>{t("stats.exactIntro")}</p>
        </div>
        <Button
          variant="ghost"
          size="icon"
          onClick={() => void stats.refetch()}
          disabled={stats.isFetching}
          aria-label={t("stats.refresh")}
          title={t("stats.refresh")}
        >
          <RefreshCwIcon size={18} aria-hidden="true" />
        </Button>
      </header>
      <div className="rec-period">
        <ToggleGroup aria-label={t("stats.period")}>
          {PERIODS.map((period) => (
            <ToggleGroupButton
              key={period}
              active={period === days}
              onClick={() => setDays(period)}
            >
              {t("stats.periodDays", { count: period })}
            </ToggleGroupButton>
          ))}
        </ToggleGroup>
        <span role="status">{stats.isFetching ? t("stats.updating") : t("stats.autoRefresh")}</span>
      </div>
      <Query
        result={stats}
        isEmpty={(data) => data.exactRadio.length === 0}
        empty={{
          icon: <HeadphonesIcon size={30} />,
          title: t("stats.collecting"),
          description: t("stats.collectingHint"),
          action: (
            <Button asChild size="sm">
              <Link href="/">{t("stats.listen")}</Link>
            </Button>
          ),
        }}
        skeleton={
          <div className="rec-loading" role="status" aria-label={t("common.loading")}>
            <div className="animate-pulse" />
            <div className="animate-pulse" />
          </div>
        }
      >
        {(data) => <Report rows={data.exactRadio} />}
      </Query>
      <TasteRules />
    </div>
  );
}

const MODES = ["personal", "autoplay", "track", "playlist"] as const;
const MODE_LABEL = {
  personal: "source.radio",
  autoplay: "source.radio:autoplay",
  track: "source.radio:track",
  playlist: "stats.playlistRadio",
} as const;

function Report({ rows: history }: { rows: ExactRadioStats[] }) {
  const t = useT();
  const [selectedVersion, setSelectedVersion] = useState<number | null>(null);
  const versions = [...new Set(history.map((row) => row.policyVersion))].sort((a, b) => b - a);
  const version =
    selectedVersion !== null && versions.includes(selectedVersion) ? selectedVersion : versions[0];
  const rows = history.filter((row) => row.policyVersion === version);
  const format = useFormat();
  const { locale } = useI18n();
  const number = new Intl.NumberFormat(locale);
  const hasDiscoveries = rows.every((row) => row.discoveryStarts !== undefined);
  const summarize = (mode: RadioMode, position?: number) => {
    const selected = rows.filter(
      (row) => row.mode === mode && (position === undefined || row.position === position),
    );
    return selected.reduce(
      (total, row) => ({
        offered: total.offered + row.offered,
        queued: total.queued + row.queued,
        started: total.started + row.started,
        discoveryStarts: total.discoveryStarts + (row.discoveryStarts ?? 0),
        measured: total.measured + row.measured,
        finished: total.finished + row.finished,
        earlySkips: total.earlySkips + row.earlySkips,
        pending: total.pending + row.pending,
        unplayed: total.unplayed + row.unplayed,
        listenedSeconds: total.listenedSeconds + row.listenedSeconds,
      }),
      {
        offered: 0,
        queued: 0,
        started: 0,
        discoveryStarts: 0,
        measured: 0,
        finished: 0,
        earlySkips: 0,
        pending: 0,
        unplayed: 0,
        listenedSeconds: 0,
      },
    );
  };

  return (
    <section className="rec-source-list">
      {versions.length > 1 && (
        <ToggleGroup aria-label={t("stats.policy")}>
          {versions.map((value) => (
            <ToggleGroupButton
              key={value}
              active={value === version}
              onClick={() => setSelectedVersion(value)}
            >
              {t("stats.policy")} v{value}
            </ToggleGroupButton>
          ))}
        </ToggleGroup>
      )}
      <p>
        {hasDiscoveries && <>{t("stats.discoveryNote")} </>}
        {t("stats.exactNote")}
      </p>
      {MODES.filter((mode) => rows.some((row) => row.mode === mode)).map((mode) => {
        const positions = [1, 2, 3].map((position) => ({
          label: position === 3 ? "3+" : String(position),
          ...summarize(mode, position),
        }));
        const totals = { label: t("stats.allPositions"), ...summarize(mode) };
        return (
          <section key={mode} className="rec-source-details">
            <h3 className="mt-4 font-semibold">{t(MODE_LABEL[mode])}</h3>
            <div className="rec-table-scroll">
              <table className="rec-table">
                <thead>
                  <tr>
                    <th scope="col">{t("stats.offerPosition")}</th>
                    <th scope="col">{t("stats.radioShown")}</th>
                    <th scope="col">{t("stats.radioQueued")}</th>
                    <th scope="col">{t("stats.radioStarted")}</th>
                    {hasDiscoveries && <th scope="col">{t("stats.discoveryStarts")}</th>}
                    <th scope="col">{t("stats.radioMeasured")}</th>
                    <th scope="col">{t("stats.radioFinished")}</th>
                    <th scope="col">{t("stats.radioEarly")}</th>
                    <th scope="col">{t("stats.radioUnplayed")}</th>
                    <th scope="col">{t("stats.radioPending")}</th>
                    <th scope="col">{t("stats.radioTime")}</th>
                  </tr>
                </thead>
                <tbody>
                  {[totals, ...positions.filter((row) => row.offered > 0)].map((row) => (
                    <tr key={row.label}>
                      <th scope="row">{row.label}</th>
                      <td>{number.format(row.offered)}</td>
                      <td>{number.format(row.queued)}</td>
                      <td>{number.format(row.started)}</td>
                      {hasDiscoveries && (
                        <td>
                          {percentLabel(row.discoveryStarts, row.started)}{" "}
                          <small>({number.format(row.discoveryStarts)})</small>
                        </td>
                      )}
                      <td>{number.format(row.measured)}</td>
                      <td>
                        {percentLabel(row.finished, row.measured)}{" "}
                        <small>({number.format(row.finished)})</small>
                      </td>
                      <td>
                        {percentLabel(row.earlySkips, row.measured)}{" "}
                        <small>({number.format(row.earlySkips)})</small>
                      </td>
                      <td>{number.format(row.unplayed)}</td>
                      <td>{number.format(row.pending)}</td>
                      <td>{format.totalDuration(row.listenedSeconds)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </section>
        );
      })}
    </section>
  );
}
