// SPDX-License-Identifier: AGPL-3.0-only

import { openDB, type DBSchema, type IDBPTransaction } from "idb";
import type { Track } from "@/lib/types";
import type { RadioSessionState } from "./playerTypes";
import { CHUNK_SIZE, packChunk, unpackChunk, type QueueChunk } from "./queueChunk";
import { radioEntry, type RadioEntry } from "./radioEntries";
import type { PersistedPlayer } from "./usePlayerStorage";

export interface Cursor extends Omit<PersistedPlayer, "queue" | "originalRanks" | "radioSession"> {
  owner: string;
  revision: number;
  queueRevision: number;
  length: number;
}

interface PlayerDatabase extends DBSchema {
  sessions: { key: string; value: Cursor };
  chunks: { key: [string, number]; value: QueueChunk };
  radio: { key: string; value: RadioSessionState | null };
  progress: { key: [string, number]; value: RadioEntry };
}

const stores = ["sessions", "chunks", "radio", "progress"] as const;
type Transaction = IDBPTransaction<PlayerDatabase, typeof stores, "readwrite">;

async function openPlayerDatabase() {
  return openDB<PlayerDatabase>("caimack-player", 1, {
    upgrade(db) {
      for (const store of stores) db.createObjectStore(store);
    },
  });
}

const range = (userId: string) => IDBKeyRange.bound([userId, 0], [userId, Infinity]);

export async function loadSession(userId: string) {
  const db = await openPlayerDatabase();
  try {
    const tx = db.transaction(stores);
    const cursor = await tx.objectStore("sessions").get(userId);
    if (!cursor) return null;
    const discarded = () => ({
      ...cursor,
      queue: [] as Track[],
      index: -1,
      originalRanks: undefined,
      radioSession: null,
    });
    if (
      !Number.isSafeInteger(cursor.length) ||
      cursor.length < 0 ||
      (cursor.length > 0 &&
        (!Number.isInteger(cursor.index) || cursor.index < 0 || cursor.index >= cursor.length))
    )
      return discarded();
    const queue: Track[] = [];
    const originalRanks = cursor.shuffle ? new Map<string, number>() : undefined;
    for (let i = 0; i < cursor.length; i += CHUNK_SIZE) {
      const chunk = await tx.objectStore("chunks").get([userId, i]);
      if (
        !chunk ||
        !Array.isArray(chunk.entries) ||
        chunk.entries.length !== Math.min(CHUNK_SIZE, cursor.length - i)
      )
        return discarded();
      try {
        unpackChunk(chunk, queue, originalRanks);
      } catch {
        return discarded();
      }
    }
    if (queue.length !== cursor.length) return discarded();
    let progress = await tx.objectStore("progress").openCursor(range(userId));
    while (progress) {
      const entry = radioEntry(queue[progress.key[1]]);
      if (entry && entry.impressionId === progress.value?.impressionId)
        Object.assign(entry, progress.value);
      progress = await progress.continue();
    }
    const radioSession = await tx.objectStore("radio").get(userId);
    await tx.done;
    return { ...cursor, queue, originalRanks, radioSession };
  } finally {
    db.close();
  }
}

export async function replaceQueue(
  tx: Transaction,
  userId: string,
  queue: Track[],
  originalRanks?: ReadonlyMap<string, number>,
) {
  const chunks = tx.objectStore("chunks");
  await chunks.delete(range(userId));
  await tx.objectStore("progress").delete(range(userId));
  for (let i = 0; i < queue.length; i += CHUNK_SIZE) {
    await chunks.put(packChunk(queue, i, originalRanks), [userId, i]);
  }
}

// The ownership check, queue replacement and cursor publication commit together.
// Explicitly abort on synchronous errors (e.g. DataCloneError) as well as failed requests.
export async function updateSession<T>(
  userId: string,
  update: (tx: Transaction, previous: Cursor | undefined) => Promise<T>,
): Promise<T> {
  const db = await openPlayerDatabase();
  try {
    const tx = db.transaction(stores, "readwrite");
    try {
      const previous = await tx.objectStore("sessions").get(userId);
      const result = await update(tx, previous);
      await tx.done;
      return result;
    } catch (error) {
      try {
        tx.abort();
      } catch {
        /* Already aborted. */
      }
      await tx.done.catch(() => {});
      throw error;
    }
  } finally {
    db.close();
  }
}
