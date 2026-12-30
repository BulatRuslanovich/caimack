// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import { ru } from "@/lib/i18n/ru";
import { availableSource, useDesktopStatus, type DesktopStatus } from "./api";
import { DownloadsPage } from "./offline";

vi.mock("./api", async (original) => ({
  ...(await original<typeof import("./api")>()),
  useDesktopStatus: vi.fn(),
}));
vi.mock("@/contexts/PlayerContext", () => ({
  usePlayerActions: () => ({ playTrack: vi.fn() }),
}));

it("chooses a matching copy online and keeps the original playable offline", () => {
  const localTracks = {
    song: {
      source: "original",
      version: "export",
      alternate: { source: "hls", version: "saved" },
    },
  } as const;
  const online = { online: true, localTracks };
  expect(availableSource(online, "song", "export")).toBe("original");
  expect(availableSource(online, "song", "saved")).toBe("hls");
  expect(availableSource(online, "song", "replacement")).toBeUndefined();
  expect(availableSource({ ...online, online: false }, "song", "replacement")).toBe("original");
  expect(availableSource({ ...online, online: false }, "missing")).toBeUndefined();
});

function render(
  sync: Partial<DesktopStatus["sync"]>,
  locale: "en" | "ru" = "en",
  server = "https://music.example",
) {
  vi.mocked(useDesktopStatus).mockReturnValue({
    server,
    allowHttp: false,
    user: null,
    online: true,
    downloads: [],
    revision: "test",
    localTracks: {},
    autoDownloads: false,
    keepInTray: true,
    sync: {
      folder: "/music",
      enabled: true,
      remote: false,
      manual: false,
      phase: "ready",
      running: false,
      paused: false,
      checkedAt: null,
      lastAt: null,
      total: 0,
      completed: 0,
      unfinished: 0,
      bytes: 0,
      trackBytes: 0,
      size: 0,
      error: null,
      pending: 0,
      rejected: [],
      ...sync,
    },
  });
  return renderToStaticMarkup(
    <QueryClientProvider client={new QueryClient()}>
      <I18nProvider initialLocale={locale} initialDictionary={locale === "ru" ? ru : en}>
        <DownloadsPage />
      </I18nProvider>
    </QueryClientProvider>,
  );
}

it("keeps HTTPS unavailable on a local HTTP server", () => {
  const page = render({}, "en", "http://127.0.0.1:8080");
  expect(page).toMatch(/<option[^>]*value="lan"[^>]*selected/);
  expect(page).toMatch(/<option[^>]*value="https"[^>]*disabled/);
  expect(page).toContain("Set an HTTPS server address");
  expect(page).not.toContain("When to sync");
});

it("shows the remote schedule and both timestamps independently of pending work", () => {
  const page = render({
    remote: true,
    manual: true,
    checkedAt: "2026-01-03T11:35:12Z",
    lastAt: "2026-01-02T10:12:34Z",
    unfinished: 12,
    pending: 2,
    phase: "waiting",
  });
  expect(page).toMatch(/<option[^>]*value="manual"[^>]*selected/);
  for (const text of [
    "mobile hotspots",
    "Waiting for an allowed network",
    "Last check",
    "Last completed update",
    "Pending changes 2",
    "Unfinished files 12",
    "Sync now",
    "Check and repair",
  ])
    expect(page).toContain(text);
});

it("shows the missing originals and free space before starting a transfer", () => {
  const page = render(
    {
      remote: true,
      phase: "confirm",
      confirmation: { count: 15, bytes: 20 * 1024 ** 2, free: 500 * 1024 ** 2 },
    },
    "ru",
  );
  expect(page).toContain('role="alert"');
  expect(page).toContain("Скачать оригиналы по HTTPS?");
  expect(page).toContain("15 треков");
  expect(page).toContain("20 МиБ");
  expect(page).toContain("Свободно 500 МиБ");
  expect(page).toContain("Отменить и поставить на паузу");
  expect(page).not.toContain("Синхронизировать сейчас");
});

it("explains how to recover from an untrusted certificate without offering HTTP fallback", () => {
  const page = render({ remote: true, phase: "error", error: "TLS certificate rejected" }, "ru");
  expect(page).toContain("Проверьте сертификат и адрес сервера.");
  expect(page).not.toContain("TLS certificate rejected");
});
