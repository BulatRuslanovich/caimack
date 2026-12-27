// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useState } from "react";
import {
  queryOptions,
  skipToken,
  useMutation,
  useQuery,
  useQueryClient,
} from "@tanstack/react-query";
import Link from "next/link";
import { ChevronDownIcon, CircleAlertIcon, CircleCheckIcon, Clock3Icon } from "lucide-react";

import { Button } from "@/components/ui/button";
import { useT } from "@/contexts/I18nContext";
import { MusicSourceIcon } from "./MusicSourceIcon";
import {
  activeImport,
  musicApi,
  refreshImports,
  type MusicCandidate,
  type MusicImport,
} from "./music";

function importItemsQuery(job: MusicImport | undefined, page: number) {
  return queryOptions({
    queryKey: ["music-import-items", job?.id, page, job?.done, job?.state],
    // Progress is part of the key. Drop superseded pages when the observer moves on.
    gcTime: 0,
    queryFn: job ? ({ signal }) => musicApi.items(job.id, page, signal) : skipToken,
  });
}

function useImportAction() {
  const client = useQueryClient();
  return useMutation({
    mutationFn: ({ id, action }: { id: string; action: "cancel" | "retry" | number }) =>
      typeof action === "number" ? musicApi.upgrade(id, action) : musicApi[action](id),
    onSuccess: (_, { id, action }) => {
      void refreshImports(client);
      void client.invalidateQueries({ queryKey: ["music-import-items", id] });
      if (typeof action === "number") {
        void client.invalidateQueries({ queryKey: ["search"] });
        void client.invalidateQueries({ queryKey: ["tracks"] });
      }
    },
  });
}

export function CurrentImport({
  job,
  labelFor,
  onReview,
  singleTrack = false,
}: {
  job?: MusicImport;
  labelFor: (id: string) => string;
  onReview?: (job: string, position: number, track: MusicCandidate) => void;
  singleTrack?: boolean;
}) {
  const t = useT();
  const [expanded, setExpanded] = useState(false);
  const trackFinished = singleTrack && job?.state === "finished" && job.total === 1;
  const { data } = useQuery({ ...importItemsQuery(job, 0), enabled: trackFinished });
  const item = trackFinished ? data?.[0] : undefined;
  const act = useImportAction();

  if (!job) {
    return (
      <p role="status" className="text-xs text-muted-foreground">
        {t("music.state.queued")}
      </p>
    );
  }

  const failed = Boolean(job.error || job.failed > 0 || job.state === "cancelled");
  const StatusIcon = failed
    ? CircleAlertIcon
    : job.state === "finished"
      ? CircleCheckIcon
      : Clock3Icon;

  return (
    <div className="flex flex-wrap items-start justify-between gap-2 text-xs">
      <details
        className="group min-w-0 flex-1"
        onToggle={(event) => setExpanded(event.currentTarget.open)}
      >
        <summary className="flex w-fit cursor-pointer list-none items-center gap-1.5 rounded-sm py-1.5 text-muted-foreground focus-visible:outline-2 focus-visible:outline-ring [&::-webkit-details-marker]:hidden">
          <StatusIcon
            size={15}
            className={failed ? "shrink-0 text-destructive" : "shrink-0"}
            aria-hidden
          />
          <span aria-live="polite">
            {act.isSuccess
              ? t("music.flacSaved")
              : item
                ? t(`music.item.${item.state}`)
                : t(`music.state.${job.state}`)}
            {job.total > 1 ? ` · ${job.done}/${job.total}` : ""}
            {job.failed > 0 && !item ? ` · ${t("music.downloadFailed")}` : ""}
          </span>
          <ChevronDownIcon size={13} className="shrink-0 group-open:rotate-180" aria-hidden />
        </summary>
        {expanded && (
          <ImportDetails
            job={job}
            labelFor={labelFor}
            onReview={onReview && ((position, track) => onReview(job.id, position, track))}
            inlineUpgrade={singleTrack}
          />
        )}
      </details>
      {item?.upgrade && !act.isSuccess && (
        <Button
          size="sm"
          className="shrink-0"
          disabled={act.isPending}
          title={labelFor(item.upgrade.source)}
          onClick={() => act.mutate({ id: job.id, action: item.position })}
        >
          <MusicSourceIcon source={item.upgrade.source} size={16} />
          {act.isPending ? t("music.replacingFlac") : t("music.replaceFlac")}
        </Button>
      )}
      {act.error && (
        <p role="alert" className="basis-full text-destructive">
          {act.error.message}
        </p>
      )}
      {job.playlistId && (
        <Button asChild size="sm" variant="primary">
          <Link href={`/playlists/${job.playlistId}`}>{t("music.openPlaylist")}</Link>
        </Button>
      )}
    </div>
  );
}

function ImportDetails({
  job,
  labelFor,
  onReview,
  inlineUpgrade,
}: {
  job: MusicImport;
  labelFor: (id: string) => string;
  onReview?: (position: number, track: MusicCandidate) => void;
  inlineUpgrade: boolean;
}) {
  const t = useT();
  const [page, setPage] = useState(0);
  const items = useQuery({
    ...importItemsQuery(job, page),
    refetchInterval: job.state === "running" ? 2500 : false,
  });
  const act = useImportAction();
  const active = activeImport(job);

  return (
    <div className="grid gap-3 rounded-lg border border-border p-3 text-sm">
      <div className="flex flex-wrap items-center gap-2">
        {active && (
          <Button
            size="sm"
            disabled={act.isPending}
            onClick={() => act.mutate({ id: job.id, action: "cancel" })}
          >
            {t("action.cancel")}
          </Button>
        )}
        {(job.state === "waiting" ||
          (!active && (job.failed > 0 || job.error || job.state === "cancelled"))) && (
          <Button
            size="sm"
            disabled={act.isPending}
            onClick={() => act.mutate({ id: job.id, action: "retry" })}
          >
            {t("music.retry")}
          </Button>
        )}
        {job.partial && <span className="text-muted-foreground">{t("music.partial")}</span>}
      </div>
      {(job.error || act.error) && (
        <p role="status" className="text-muted-foreground">
          {act.error?.message ?? job.error}
        </p>
      )}
      {items.data && items.data.length > 0 && (
        <ul className="divide-y divide-border">
          {items.data.map((item) => {
            const selected = item.attempts.findLast((attempt) => attempt.state === "selected");
            return (
              <li key={item.position} className="grid gap-1 py-2">
                <p>
                  {item.track.artist} — {item.track.title}
                </p>
                <p className="text-xs text-muted-foreground">
                  {t(`music.item.${item.state}`)}
                  {selected ? ` · ${labelFor(selected.source)}` : ""}
                  {item.error ? ` · ${item.error}` : ""}
                </p>
                {item.attempts.some((attempt) => attempt.error) && (
                  <details className="text-xs text-muted-foreground">
                    <summary className="cursor-pointer">{t("music.attempts")}</summary>
                    {item.attempts
                      .filter((attempt) => attempt.error)
                      .map((attempt, index) => (
                        <p key={index}>
                          {labelFor(attempt.source)} · {attempt.error}
                        </p>
                      ))}
                  </details>
                )}
                {onReview && !active && (item.state === "review" || item.state === "failed") && (
                  <Button
                    className="w-fit"
                    size="sm"
                    onClick={() => onReview(item.position, item.track)}
                  >
                    {t("music.chooseManually")}
                  </Button>
                )}
                {item.upgrade && !active && !inlineUpgrade && (
                  <Button
                    className="w-fit"
                    size="sm"
                    disabled={act.isPending}
                    onClick={() => act.mutate({ id: job.id, action: item.position })}
                  >
                    {t("music.replaceFlac")}
                  </Button>
                )}
              </li>
            );
          })}
        </ul>
      )}
      {job.total > 100 && (
        <div className="flex gap-2">
          <Button size="sm" disabled={page === 0} onClick={() => setPage(page - 1)}>
            {t("music.previous")}
          </Button>
          <Button
            size="sm"
            disabled={(page + 1) * 100 >= job.total}
            onClick={() => setPage(page + 1)}
          >
            {t("music.next")}
          </Button>
        </div>
      )}
    </div>
  );
}
