// SPDX-License-Identifier: AGPL-3.0-only

import { expect, it } from "vitest";
import { ConnectRetry } from "./connectRetry";

it("backs off a minute of outages and only resets connection delay on a snapshot", () => {
  const retry = new ConnectRetry();
  let elapsed = 0,
    refreshes = 0,
    attempts = 0;
  while (elapsed < 60000) {
    const delay = retry.delay();
    expect(delay).toBeLessThanOrEqual(30000);
    expect(delay).toBeGreaterThanOrEqual(Math.min(22500, 1500 * 2 ** attempts));
    elapsed += delay;
    if (elapsed < 60000 && retry.shouldRefresh(elapsed)) refreshes++;
    attempts++;
  }
  expect(attempts).toBeLessThanOrEqual(6);
  expect(refreshes).toBe(1);
  retry.connected();
  expect(retry.delay()).toBeLessThanOrEqual(2000);
  expect(retry.shouldRefresh(60000)).toBe(false);
  expect(retry.shouldRefresh(62000)).toBe(true);
});
