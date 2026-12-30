// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, expect, it, vi } from "vitest";
import {
  ConnectReports,
  snapshotConnection,
  sameQueue,
  withinConnectLimit,
} from "./connectReports";
import type { ConnectPlayback } from "./connect";

it("only the current event stream can rebind a renderer after a restart", () => {
  const snapshot = (epoch: string, version: number, connectionId: string) => ({
    epoch,
    version,
    playback: null,
    devices: [{ id: "phone", name: "Phone", connectionId }],
  });
  const old = snapshot("before", 9, "first");
  const current = snapshot("after", 1, "second");
  expect(snapshotConnection(old, current, "phone", null, true)).toBe("second");
  expect(snapshotConnection(old, old, "phone", null, false)).toBeNull();
  expect(snapshotConnection(current, old, "phone", "second", false)).toBeNull();
  expect(
    snapshotConnection(current, snapshot("after", 2, "third"), "phone", "second", false),
  ).toBeNull();
  expect(
    snapshotConnection(current, snapshot("after", 0, "second"), "phone", "second", true),
  ).toBeNull();
  expect(
    snapshotConnection(current, snapshot("after", 2, "second"), "phone", "second", false),
  ).toBe("second");
});

afterEach(() => {
  vi.useRealTimers();
});
it.each([100, 5000, 9000])(
  "keeps a single latest tick with %i ms transport latency",
  async (ms) => {
    vi.useFakeTimers();
    const reports = new ConnectReports();
    const calls: number[] = [];
    const first = reports.request(
      (signal) =>
        new Promise<void>((resolve) => {
          calls.push(0);
          setTimeout(resolve, ms);
          signal.addEventListener("abort", () => resolve());
        }),
    );
    await vi.advanceTimersByTimeAsync(1);
    const pending = Array.from({ length: 50 }, (_, i) =>
      reports.request(async () => {
        calls.push(i + 1);
      }),
    );
    expect(new Set(pending).size).toBe(1);
    await vi.advanceTimersByTimeAsync(Math.min(ms, 8000));
    await Promise.all([first, ...pending]);
    expect(calls).toEqual([0, 50]);
  },
);
it("preempts background work and waits for the command's own response", async () => {
  const reports = new ConnectReports();
  const stale = vi.fn();
  const response = Promise.withResolvers<void>();
  const background = reports.request(
    (signal) => new Promise<void>((resolve) => signal.addEventListener("abort", () => resolve())),
  );
  await Promise.resolve();
  const tick = reports.request(stale);
  const ack = vi.fn();
  const command = reports.request(() => response.promise, new AbortController().signal).then(ack);
  await Promise.all([background, tick]);
  expect(stale).not.toHaveBeenCalled();
  expect(ack).not.toHaveBeenCalled();
  response.resolve();
  await command;
  expect(ack).toHaveBeenCalledOnce();
});
it("checks device and ordering including duplicates and the server limit", () => {
  const active = { deviceId: "a", trackIds: ["a", "a"], order: [0, 1] } as ConnectPlayback;
  expect(sameQueue(active, "a", active)).toBe(true);
  expect(sameQueue(active, "b", active)).toBe(false);
  expect(sameQueue(active, "a", { ...active, order: [1, 0] })).toBe(false);
  expect([9999, 10000, 10001].map(withinConnectLimit)).toEqual([true, true, false]);
});
