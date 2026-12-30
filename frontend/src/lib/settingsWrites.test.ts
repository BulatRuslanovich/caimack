// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient } from "@tanstack/react-query";
import { afterEach, expect, it, vi } from "vitest";
import { api } from "./api";
import { DEFAULTS, settingsOptions, writeSettings } from "./settingsWrites";
import type { UserSettings } from "./types";

afterEach(() => {
  vi.restoreAllMocks();
});
const key = settingsOptions().queryKey;
it("uses the last confirmed settings without a second GET even when an old read finishes late", async () => {
  const client = new QueryClient();
  const old = Promise.withResolvers<UserSettings>();
  const first = Promise.withResolvers<UserSettings>();
  const saved = { ...DEFAULTS, quality: "Low" as const, timeZone: "Europe/Moscow" };
  const read = vi.spyOn(api, "settings").mockReturnValueOnce(old.promise);
  const put = vi
    .spyOn(api, "updateSettings")
    .mockReturnValueOnce(first.promise)
    .mockResolvedValue(saved);
  const stale = client.fetchQuery(settingsOptions()).catch(() => {});
  await vi.waitFor(() => expect(read).toHaveBeenCalledTimes(1));
  const zone = writeSettings(client, { timeZone: saved.timeZone });
  const quality = writeSettings(client, { quality: "Low" });
  await Promise.resolve();
  expect(read.mock.calls[0][0]?.aborted).toBe(true);
  expect(put).toHaveBeenCalledTimes(1);
  first.resolve({ ...DEFAULTS, timeZone: saved.timeZone });
  await zone;
  expect(client.getQueryData(key)).toEqual(saved);
  await quality;
  old.resolve(DEFAULTS);
  await stale;
  expect(read).toHaveBeenCalledTimes(1);
  expect(client.getQueryData(key)).toEqual(saved);
});
it("checks the server when a write response is lost", async () => {
  const client = new QueryClient();
  const saved = { ...DEFAULTS, disableAutoTransfer: true };
  vi.spyOn(api, "updateSettings").mockRejectedValueOnce(new Error("lost response"));
  vi.spyOn(api, "settings").mockResolvedValue(saved);
  await expect(writeSettings(client, { disableAutoTransfer: true })).rejects.toThrow(
    "lost response",
  );
  await vi.waitFor(() => expect(client.getQueryData(key)).toEqual(saved));
  client.clear();
});

it("rolls back only the failed patch and detaches writes on logout", async () => {
  const client = new QueryClient();
  const last = Promise.withResolvers<UserSettings>();
  const put = vi
    .spyOn(api, "updateSettings")
    .mockRejectedValueOnce(new Error("failure"))
    .mockReturnValueOnce(last.promise);
  const zone = writeSettings(client, { timeZone: "Europe/Moscow" });
  const quality = writeSettings(client, { quality: "Original" });
  await expect(zone).rejects.toThrow("failure");
  expect(client.getQueryData(key)).toEqual({ ...DEFAULTS, quality: "Original" });
  const skipped = writeSettings(client, { quality: "Low" });
  client.clear();
  client.setQueryData(key, DEFAULTS);
  last.resolve({ ...DEFAULTS, quality: "Original" });
  await Promise.all([quality, skipped]);
  expect(put).toHaveBeenCalledTimes(2);
  expect(client.getQueryData(key)).toEqual(DEFAULTS);
});
