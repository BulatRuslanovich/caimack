// SPDX-License-Identifier: AGPL-3.0-only

import { expect, it } from "vitest";
import { availableIntegrations } from "./registry";

it("exposes only client integrations advertised by the server to administrators", () => {
  const enabled = ["vk", "server-only", "yandex"];
  expect(availableIntegrations(true, undefined, false)).toEqual([]);
  expect(availableIntegrations(false, enabled, false)).toEqual([]);
  expect(availableIntegrations(true, enabled, false).map(({ id }) => id)).toEqual(["yandex", "vk"]);
});

it("excludes the browser bridge from desktop", () => {
  const integrations = availableIntegrations(true, ["vk", "yandex"], true);
  expect(integrations.map(({ id }) => id)).toEqual(["yandex"]);
  expect(integrations.some(({ Runtime }) => Runtime)).toBe(false);
});
