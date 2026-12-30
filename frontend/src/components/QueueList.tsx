// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { isDesktop } from "@/desktop/runtime";
import { DownloadBadge } from "@/desktop/offline";

import { useT } from "@/contexts/I18nContext";
import { usePlayerActions, useQueueView } from "@/contexts/PlayerContext";
import { api } from "@/lib/api";
import { cn } from "@/lib/cn";
import { formatArtists, formatDuration } from "@/lib/format";
import { reasonLabel } from "@/lib/recommendationReason";
import type { QueueSignals, RadioFocus, RecommendationReason, Track } from "@/lib/types";
import { useInvalidate } from "@/lib/useInvalidate";
import { useRecommendations } from "@/lib/useRecommendations";
import { useToast } from "@/lib/useToast";
import { type DragEndEvent } from "@dnd-kit/core";
import { defaultAnimateLayoutChanges, useSortable } from "@dnd-kit/sortable";
import { CSS } from "@dnd-kit/utilities";
import {
  ArrowDownIcon,
  ArrowUpIcon,
  ChevronRightIcon,
  EllipsisVerticalIcon,
  ListMusicIcon,
  ListVideoIcon,
  PauseIcon,
  SkipForwardIcon,
  Trash2Icon,
} from "lucide-react";
import dynamic from "next/dynamic";
import { memo, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { TrackCover } from "./Cover";
import { EmptyState } from "./EmptyState";
import { NowPlayingBars } from "./PlaybackIndicators";
import { Button } from "./ui/button";
import { Switch } from "./ui/switch";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "./ui/dropdown-menu";
import { ToggleGroup, ToggleGroupButton } from "./ui/toggle-group";
import { DragHandle, VerticalSortable } from "./VerticalSortable";

import { queueRanks } from "@/lib/playback/playerQueue";
import { queueEntryKey, sameQueueEntryOrder } from "@/lib/playback/queueEntries";
import { QueueViewport } from "./QueueViewport";

const RADIO_FOCUSES: RadioFocus[] = ["closer", "balanced", "wider"];
const PlaylistDialog = dynamic(() => import("./PlaylistDialog").then((m) => m.PlaylistDialog));

export function QueueList() {
  const recommendations = useRecommendations();
  const player = useQueueView();
  const actions = usePlayerActions();
  const t = useT();
  const { notify } = useToast("queue-edit");
  const invalidate = useInvalidate();
  const list = useRef<HTMLOListElement>(null);
  const [menuId, setMenuId] = useState<string | null>(null);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [showHistory, setShowHistory] = useState(false);
  const [editing, setEditing] = useState(false);
  const [landed, setLanded] = useState<string | null>(null);
  const [pending, setPending] = useState<{ source: Track[]; queue: Track[] } | null>(null);
  const waiting = pending !== null && sameQueueEntryOrder(player.queue, pending.source);
  // Keep the dropped order while a remote player acknowledges the command.
  // A changed authoritative order confirms it or supersedes it.
  if (pending !== null && !waiting) setPending(null);
  const queue = waiting ? pending.queue : player.queue;
  useEffect(() => {
    if (!pending) return;
    const timer = window.setTimeout(() => setPending(null), 12_500);
    return () => window.clearTimeout(timer);
  }, [pending]);
  const { snapshotQueue, removeFromQueue, restoreQueue, skipQueueTo } = actions;
  const undoable = useCallback(
    (message: string, snapshot: ReturnType<typeof snapshotQueue>) => {
      notify(message, "info", { label: t("action.undo"), run: () => restoreQueue(snapshot) });
    },
    [notify, restoreQueue, t],
  );
  const skipTo = useCallback(
    (index: number, track: Track) => {
      const snapshot = snapshotQueue();
      if (index <= snapshot.index || snapshot.queue[index] !== track) return;
      skipQueueTo(index);
      list.current?.scrollTo({ top: 0 });
      undoable(t("queue.skippedTo", { title: track.title }), snapshot);
    },
    [snapshotQueue, skipQueueTo, undoable, t],
  );
  const remove = useCallback(
    (index: number, track: Track) => {
      const snapshot = snapshotQueue();
      removeFromQueue(index);
      undoable(t("queue.removed", { title: track.title }), snapshot);
    },
    [snapshotQueue, removeFromQueue, undoable, t],
  );

  const sourceIndices = useMemo(() => queueRanks(player.queue), [player.queue]);
  const indices = useMemo(
    () => (queue === player.queue ? sourceIndices : queueRanks(queue)),
    [queue, player.queue, sourceIndices],
  );
  const currentKey =
    player.queue[player.currentIndex] && queueEntryKey(player.queue[player.currentIndex]);
  const currentIndex = indices.get(currentKey) ?? -1;
  const played = Math.max(currentIndex, 0);
  const firstShown = showHistory
    ? 0
    : Math.min(played, (landed ? indices.get(landed) : undefined) ?? played);
  const keys = useMemo(() => queue.map(queueEntryKey), [queue]);
  const shown = useMemo(() => (firstShown ? keys.slice(firstShown) : keys), [keys, firstShown]);
  const getItemKey = useCallback((index: number) => shown[index], [shown]);
  const indexOf = (key: string | null) =>
    key === null ? -1 : (indices.get(key) ?? -1) - firstShown;
  const seedId = player.radioSession?.seedTrackId;
  const seedTitle = useMemo(
    () => (seedId ? player.queue.find((track) => track.id === seedId)?.title : undefined),
    [player.queue, seedId],
  );

  if (player.queue.length === 0) {
    return <EmptyState bare icon={<ListVideoIcon size={24} />} title={t("queue.empty")} />;
  }

  const radioNote =
    player.radio === "loading"
      ? t("queue.radioLoading")
      : player.radio === "empty"
        ? t("queue.radioEmpty")
        : player.radio === "failed"
          ? t("queue.radioFailed")
          : null;

  const move = (from: number, to: number) => {
    if (waiting || from < 0 || to < 0 || to >= player.queue.length || from === to) return;
    const next = [...player.queue];
    next.splice(to, 0, ...next.splice(from, 1));
    setLanded(queueEntryKey(player.queue[from]));
    setPending({ source: player.queue, queue: next });
    actions.moveInQueue(from, to);
  };

  const onDragEnd = (event: DragEndEvent) => {
    const { active, over } = event;
    if (!over || active.id === over.id) return;
    move(sourceIndices.get(String(active.id)) ?? -1, sourceIndices.get(String(over.id)) ?? -1);
  };

  const radioFrom = player.radioFrom();
  const radioStart = Math.max(radioFrom, currentIndex + 1);
  const radioLabel = seedTitle ? t("queue.radioFrom", { title: seedTitle }) : t("queue.similar");

  const saveAsPlaylist = async (playlistId: string) => {
    try {
      await api.addToPlaylist(
        playlistId,
        player.queue.map((track) => track.id),
      );
    } finally {
      invalidate("playlists");
    }
  };

  return (
    <>
      <div className="mb-1.5 flex shrink-0 flex-wrap items-center justify-between gap-2 px-0.5 pt-1 pb-2.5">
        <span className="min-w-0 truncate text-sm text-muted-foreground">
          {t("count.tracks", { count: player.queue.length })}
        </span>

        <div className="flex flex-wrap items-center gap-3">
          <SaveQueueButton onSave={saveAsPlaylist} />

          <Button
            variant="text"
            size="auto"
            className="min-h-10 text-sm"
            aria-pressed={editing}
            onClick={() => setEditing((value) => !value)}
          >
            {editing ? t("queue.finishEditing") : t("queue.edit")}
          </Button>

          <Button
            variant="text"
            size="auto"
            className="min-h-10 text-sm"
            onClick={() => {
              const snapshot = actions.snapshotQueue();
              actions.clearQueue();
              undoable(t("queue.cleared"), snapshot);
            }}
          >
            {t("action.clear")}
          </Button>
        </div>
      </div>

      {recommendations && (
        <label className="mb-2 flex shrink-0 items-center justify-between gap-3 px-0.5 text-sm text-muted-foreground">
          {t("queue.autoplay")}
          <Switch checked={player.autoplay} onCheckedChange={actions.setAutoplay} />
        </label>
      )}

      {recommendations && player.radioSession && (
        <ToggleGroup aria-label={t("radio.focus")} className="mb-2 gap-x-4 px-0.5">
          {RADIO_FOCUSES.map((focus) => (
            <ToggleGroupButton
              key={focus}
              active={(player.radioSession?.focus ?? "balanced") === focus}
              onClick={() => actions.setRadioFocus(focus)}
            >
              {t(`radio.focus.${focus}`)}
            </ToggleGroupButton>
          ))}
        </ToggleGroup>
      )}

      {played > 0 && (
        <div>
          <button
            type="button"
            onClick={() => setShowHistory((shown) => !shown)}
            aria-expanded={showHistory}
            className="flex w-full items-center gap-1.5 rounded-sm px-1.5 py-1.5 text-left text-xs text-muted-foreground hover:text-foreground"
          >
            <ChevronRightIcon
              size={14}
              className={cn("transition-transform", showHistory && "rotate-90")}
            />
            {t("queue.history", { count: played })}
          </button>
        </div>
      )}

      <VerticalSortable
        constrainToScroll
        items={shown}
        onDragEnd={onDragEnd}
        onActiveChange={(id) => {
          setActiveId(id);
          if (id !== null) setLanded(null);
        }}
      >
        <QueueViewport
          list={list}
          activeId={activeId}
          initialIndex={Math.max(0, currentIndex - firstShown)}
          count={shown.length}
          getItemKey={getItemKey}
          indexOf={indexOf}
          menuId={menuId}
          renderRow={(offset) => {
            const index = firstShown + offset,
              track = queue[index];
            return (
              <QueueRow
                key={queueEntryKey(track)}
                track={track}
                index={sourceIndices.get(queueEntryKey(track)) ?? -1}
                isCurrent={index === currentIndex}
                isPlaying={index === currentIndex && player.isPlaying}
                landed={queueEntryKey(track) === landed}
                disabled={waiting}
                editing={editing}
                canMoveDown={
                  (sourceIndices.get(queueEntryKey(track)) ?? -1) < player.queue.length - 1
                }
                section={
                  index === radioStart && radioStart < player.queue.length
                    ? radioLabel
                    : index === currentIndex + 1 && currentIndex >= 0
                      ? t("queue.upNext")
                      : undefined
                }
                reason={
                  index === currentIndex || index === currentIndex + 1
                    ? player.radioSession?.reasons[track.id]
                    : undefined
                }
                signals={player.radioSession?.signals?.[track.id]}
                onPlay={actions.jumpTo}
                onSkipTo={index > currentIndex ? skipTo : undefined}
                onRemove={remove}
                onMove={move}
                onMenu={setMenuId}
              />
            );
          }}
        />
      </VerticalSortable>

      {radioNote && (
        <p
          role="status"
          className={cn(
            "p-3 text-center text-sm",
            player.radio === "loading" ? "text-primary" : "text-muted-foreground",
          )}
        >
          {radioNote}
        </p>
      )}
    </>
  );
}

function SaveQueueButton({ onSave }: { onSave: (playlistId: string) => Promise<void> }) {
  const t = useT();
  const [open, setOpen] = useState(false);

  return (
    <>
      <Button
        variant="ghost"
        size="icon-sm"
        onClick={() => setOpen(true)}
        aria-label={t("queue.saveAsPlaylist")}
        title={t("queue.saveAsPlaylist")}
      >
        <ListMusicIcon size={16} />
      </Button>

      {open && (
        <PlaylistDialog
          onClose={() => setOpen(false)}
          afterCreate={onSave}
          successMessage={t("queue.savedAsPlaylist")}
        />
      )}
    </>
  );
}

const QueueRow = memo(function QueueRow({
  track,
  index,
  isCurrent,
  isPlaying,
  landed,
  disabled,
  editing,
  canMoveDown,
  section,
  reason,
  signals,
  onPlay,
  onSkipTo,
  onRemove,
  onMove,
  onMenu,
}: {
  track: Track;
  index: number;
  isCurrent: boolean;
  isPlaying: boolean;
  landed: boolean;
  disabled: boolean;
  editing: boolean;
  canMoveDown: boolean;
  section?: string;
  reason?: RecommendationReason;
  signals?: QueueSignals;
  onPlay: (index: number) => void;
  onSkipTo?: (index: number, track: Track) => void;
  onRemove: (index: number, track: Track) => void;
  onMenu: (id: string | null) => void;
  onMove: (from: number, to: number) => void;
}) {
  const t = useT();
  const { attributes, listeners, setNodeRef, transform, transition, isDragging } = useSortable({
    id: queueEntryKey(track),
    disabled: disabled || !editing,
    animateLayoutChanges: (args) => !landed && defaultAnimateLayoutChanges(args),
  });

  return (
    <>
      {section && (
        <div aria-hidden="true" className="px-1.5 pt-2 pb-1 text-xs text-muted-foreground">
          {section}
        </div>
      )}

      <div
        ref={setNodeRef}
        data-current={isCurrent ? "true" : undefined}
        style={{ transform: CSS.Transform.toString(transform), transition }}
        className={cn(
          "queue-row group relative flex min-h-16 items-center gap-1 rounded-md hover:bg-card",
          isDragging && "z-10 opacity-90 shadow-pop",
        )}
      >
        {editing && (
          <DragHandle
            {...attributes}
            {...listeners}
            aria-label={t("tracks.reorderNamed", { title: track.title })}
            disabled={disabled}
            className="ml-1 flex min-h-11 w-8 shrink-0 items-center justify-center opacity-100"
          />
        )}

        <button
          type="button"
          onClick={() => onPlay(index)}
          aria-current={isCurrent}
          className="flex min-h-16 min-w-0 flex-1 items-center gap-2.5 rounded-sm p-2 text-left focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-ring"
        >
          <span className="relative shrink-0">
            <TrackCover track={track} size={40} />
            {isCurrent && (
              <span className="absolute inset-0 grid place-items-center rounded-xs bg-black/55 text-white">
                {isPlaying ? <NowPlayingBars /> : <PauseIcon size={18} aria-hidden="true" />}
              </span>
            )}
          </span>
          <span className="flex min-w-0 flex-1 flex-col">
            <span className="queue-title line-clamp-2 text-sm leading-5 font-semibold wrap-anywhere">
              {track.title}
            </span>
            <span className="library-secondary truncate text-[0.8125rem] leading-5">
              {formatArtists(track)}
            </span>
            {reason && (
              <span className="library-tertiary flex min-w-0 items-center gap-1.5 text-xs">
                {signals?.explore && (
                  <span className="shrink-0 rounded-full bg-raised px-1.5 py-px font-medium text-primary">
                    {t("queue.explore")}
                  </span>
                )}
                <span className="truncate">{reasonLabel(reason, t)}</span>
              </span>
            )}
          </span>
          <span className="text-xs text-muted-foreground tabular-nums max-sm:hidden">
            {formatDuration(track.durationSeconds)}
          </span>
        </button>

        {isDesktop && <DownloadBadge id={track.id} />}
        {editing ? (
          <Button
            variant="ghost"
            size="icon-lg"
            className="mr-1 shrink-0"
            disabled={disabled}
            onClick={() => onRemove(index, track)}
            aria-label={t("queue.removeNamed", { title: track.title })}
          >
            <Trash2Icon size={16} />
          </Button>
        ) : (
          <DropdownMenu onOpenChange={(open) => onMenu(open ? queueEntryKey(track) : null)}>
            <DropdownMenuTrigger asChild>
              <Button
                variant="ghost"
                size="icon-lg"
                className="mr-1 shrink-0"
                aria-label={t("tracks.moreActions", { title: track.title })}
              >
                <EllipsisVerticalIcon size={20} />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent>
              {onSkipTo && (
                <DropdownMenuItem disabled={disabled} onSelect={() => onSkipTo(index, track)}>
                  <SkipForwardIcon />
                  {t("queue.skipTo")}
                </DropdownMenuItem>
              )}
              <DropdownMenuItem
                disabled={disabled || index <= 0}
                onSelect={() => onMove(index, index - 1)}
              >
                <ArrowUpIcon />
                {t("queue.moveUp")}
              </DropdownMenuItem>
              <DropdownMenuItem
                disabled={disabled || !canMoveDown}
                onSelect={() => onMove(index, index + 1)}
              >
                <ArrowDownIcon />
                {t("queue.moveDown")}
              </DropdownMenuItem>
              <DropdownMenuItem disabled={disabled} onSelect={() => onRemove(index, track)}>
                <Trash2Icon />
                {t("queue.removeNamed", { title: track.title })}
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        )}
      </div>
    </>
  );
});
