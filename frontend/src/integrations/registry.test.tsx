// SPDX-License-Identifier: AGPL-3.0-only

import { renderToStaticMarkup } from "react-dom/server";
import { beforeEach, expect, it, vi } from "vitest";
import { useAvailableIntegrations } from "./registry";

const state = vi.hoisted(() => ({
  isAdmin: true,
  supportedIntegrations: undefined as string[] | undefined,
  desktop: false,
}));

vi.mock("@/contexts/AuthContext", () => ({ useAuth: () => state }));
vi.mock("@/desktop/runtime", () => ({
  get isDesktop() {
    return state.desktop;
  },
}));
vi.mock("./vk/MusicBrowserRuntime", () => ({ MusicBrowserRuntime: () => null }));

function List() {
  const available = useAvailableIntegrations();
  return <div>{available.map(({ id }) => id).join(",")}</div>;
}

beforeEach(() => {
  state.isAdmin = true;
  state.supportedIntegrations = undefined;
  state.desktop = false;
});

it("exposes only compiled integrations advertised by the server to administrators", () => {
  expect(renderToStaticMarkup(<List />)).toBe("<div></div>");
  state.supportedIntegrations = ["yandex", "vk", "server-only"];
  expect(renderToStaticMarkup(<List />)).toBe("<div>yandex,vk</div>");
  state.supportedIntegrations = ["vk"];
  expect(renderToStaticMarkup(<List />)).toBe("<div>vk</div>");
  state.isAdmin = false;
  expect(renderToStaticMarkup(<List />)).toBe("<div></div>");
});

it("hides web-only integration settings in the desktop app", () => {
  state.desktop = true;
  state.supportedIntegrations = ["yandex", "vk"];
  expect(renderToStaticMarkup(<List />)).toBe("<div>yandex</div>");
});
