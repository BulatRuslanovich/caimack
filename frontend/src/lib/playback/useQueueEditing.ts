// SPDX-License-Identifier: AGPL-3.0-only

import { useCallback, type Dispatch, type RefObject, type SetStateAction } from "react";
import { recordEvent } from "@/lib/events";
import { canPlayLocally } from "@/desktop/api";
import { tagSource } from "@/lib/playback/playSource";
import {
  appendTrack,
  indexAfterRemoval,
  insertAfter,
  moveInQueue as reorderQueue,
  remapIndexAfterMove,
} from "@/lib/playback/playerQueue";
import type { Track } from "@/lib/types";
import { withRadioEntry } from "./radioEntries";

interface QueueEditingInput {
  queueRef: RefObject<Track[]>;
  orderRef: RefObject<number[]>;
  live: RefObject<{ currentIndex: number; shuffle: boolean }>;
  applyQueue: (queue: Track[], order: number[]) => void;
  updateQueue: (queue: Track[], order: number[]) => void;
  setCurrentIndex: Dispatch<SetStateAction<number>>;
  noteRadioInsert: (at: number, previousLength: number) => void;
  pinRadioTrack: (trackId: string) => void;
}

export function useQueueEditing({
  queueRef,
  orderRef,
  live,
  applyQueue,
  updateQueue,
  setCurrentIndex,
  noteRadioInsert,
  pinRadioTrack,
}: QueueEditingInput) {
  const addToQueue = useCallback(
    (track: Track) => {
      if (!canPlayLocally(track.id)) return;
      recordEvent({ type: "trackAddedToQueue", trackId: track.id });
      tagSource([track.id], "queue");
      pinRadioTrack(track.id);

      const next = appendTrack(queueRef.current, orderRef.current, withRadioEntry(track));
      applyQueue(next.queue, next.order);

      setCurrentIndex((index) => (index < 0 ? 0 : index));
    },
    [applyQueue, orderRef, queueRef, setCurrentIndex, pinRadioTrack],
  );

  const playNext = useCallback(
    (track: Track) => {
      if (!canPlayLocally(track.id)) return;
      const current = queueRef.current;
      const { currentIndex } = live.current;
      if (current.length === 0 || currentIndex < 0) {
        addToQueue(track);
        return;
      }

      recordEvent({ type: "trackAddedToQueue", trackId: track.id });
      tagSource([track.id], "queue");
      pinRadioTrack(track.id);

      const next = insertAfter(current, orderRef.current, currentIndex, withRadioEntry(track));

      noteRadioInsert(currentIndex + 1, current.length);

      applyQueue(next.queue, next.order);
    },
    [addToQueue, applyQueue, live, noteRadioInsert, orderRef, queueRef, pinRadioTrack],
  );

  const removeFromQueue = useCallback(
    (index: number) => {
      const current = queueRef.current;
      if (index < 0 || index >= current.length) return;

      const remaining = current.filter((_, position) => position !== index);
      applyQueue(
        remaining,
        remaining.map((_, position) => position),
      );

      setCurrentIndex((activeIndex) => indexAfterRemoval(index, activeIndex, remaining.length));
    },
    [applyQueue, queueRef, setCurrentIndex],
  );

  const moveInQueue = useCallback(
    (from: number, to: number) => {
      const current = queueRef.current;
      const next = reorderQueue(current, orderRef.current, from, to);
      if (next.queue === current) return;
      tagSource([current[from].id], "queue");
      pinRadioTrack(current[from].id);

      applyQueue(next.queue, next.order);
      setCurrentIndex((index) => (index < 0 ? index : remapIndexAfterMove(from, to, index)));
    },
    [applyQueue, orderRef, queueRef, setCurrentIndex, pinRadioTrack],
  );

  const patchTrack = useCallback(
    (trackId: string, changes: Partial<Track>) => {
      updateQueue(
        queueRef.current.map((track) => (track.id === trackId ? { ...track, ...changes } : track)),
        orderRef.current,
      );
    },
    [updateQueue, orderRef, queueRef],
  );

  return { addToQueue, playNext, removeFromQueue, moveInQueue, patchTrack };
}
