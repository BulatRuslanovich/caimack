// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { readStoredJson, writeStored } from "@/lib/storage";

const STORAGE_KEY = "music-streaming.recent-searches";

const LIMIT = 8;

const NONE: string[] = [];

const listeners = new Set<() => void>();

let value: string[] | undefined;

function notify() {
  for (const listener of listeners) listener();
}

function snapshot(): string[] {
  if (!value) {
    const stored = readStoredJson(STORAGE_KEY);
    value = Array.isArray(stored)
      ? stored.filter((entry): entry is string => typeof entry === "string").slice(0, LIMIT)
      : NONE;
  }
  return value;
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function save(next: string[]) {
  value = next;
  writeStored(STORAGE_KEY, next.length > 0 ? JSON.stringify(next) : null);
  notify();
}

export function rememberSearch(query: string) {
  const trimmed = query.trim();
  if (!trimmed) return;

  const key = trimmed.toLocaleLowerCase();
  save(
    [trimmed, ...snapshot().filter((entry) => entry.toLocaleLowerCase() !== key)].slice(0, LIMIT),
  );
}

export function forgetSearch(query: string) {
  save(snapshot().filter((entry) => entry !== query));
}

export function clearSearches() {
  save(NONE);
}

export function useRecentSearches(): string[] {
  return useSyncExternalStore(subscribe, snapshot, () => NONE);
}
