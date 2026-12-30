// SPDX-License-Identifier: AGPL-3.0-only

import { queryOptions, type QueryClient } from "@tanstack/react-query";
import { api } from "./api";
import type { UserSettings } from "./types";

export const DEFAULTS: UserSettings = {
  quality: "Normal",
  timeZone: "UTC",
  disableAutoTransfer: false,
};
const key = ["settings"] as const;
interface Writes {
  confirmed: UserSettings;
  pending: Partial<UserSettings>[];
  tail: Promise<void>;
}
// Clearing the cache on logout detaches even an in-flight write from the next session.
const writes = new WeakMap<object, Writes>();
const current = (client: QueryClient) => client.getQueryCache().find({ queryKey: key });

export const settingsOptions = () =>
  queryOptions({
    queryKey: key,
    queryFn: async ({ client, signal }) => {
      const query = current(client);
      if (query) await writes.get(query)?.tail;
      signal.throwIfAborted();
      return api.settings(signal);
    },
    meta: { hasOfflineFallback: true },
  });

export function writeSettings(client: QueryClient, changes: Partial<UserSettings>) {
  void client.cancelQueries({ queryKey: key });
  const confirmed = client.getQueryData<UserSettings>(key) ?? DEFAULTS;
  client.setQueryData<UserSettings>(key, { ...confirmed, ...changes });
  const query = current(client)!;
  const state: Writes = writes.get(query) ?? { confirmed, pending: [], tail: Promise.resolve() };
  writes.set(query, state);
  state.pending.push(changes);
  const write = state.tail.then(async () => {
    if (current(client) !== query) return;
    let saved = false;
    try {
      state.confirmed = await api.updateSettings(changes);
      saved = true;
    } finally {
      state.pending.shift();
      if (current(client) === query) {
        client.setQueryData(key, Object.assign({}, state.confirmed, ...state.pending));
        if (!state.pending.length) {
          writes.delete(query);
          // A lost response can still mean the server applied the change.
          if (!saved)
            void client.fetchQuery({ ...settingsOptions(), staleTime: 0 }).catch(() => {});
        }
      }
    }
  });
  state.tail = write.catch(() => {});
  return write;
}
