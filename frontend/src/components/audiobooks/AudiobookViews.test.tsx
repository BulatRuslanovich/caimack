// SPDX-License-Identifier: AGPL-3.0-only

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import type { Audiobook } from "@/lib/audiobooks";
import { AudiobooksPage } from "./AudiobookViews";

const session = vi.hoisted(() => ({
  isDesktop: false,
  isAdmin: false,
  enabled: true,
  books: [] as Audiobook[],
}));
vi.mock("@/desktop/runtime", () => session);
vi.mock("@/contexts/AuthContext", () => ({ useAuth: () => session }));
vi.mock("@/contexts/I18nContext", () => {
  const t = (key: string) => key;
  return { useT: () => t, useI18n: () => ({ locale: "en", t }) };
});
vi.mock("@/contexts/AudiobookContext", () => ({
  useAudiobooks: () => ({
    enabled: session.enabled,
    books: session.books,
    result: {},
    downloaded: new Set(),
    online: true,
    player: {},
  }),
}));

it.each([false, true])(
  "shows the downloaded filter only in the desktop client (desktop=%s)",
  (desktop) => {
    Object.assign(session, { isDesktop: desktop, isAdmin: false, enabled: true });
    const html = renderToStaticMarkup(<AudiobooksPage />);
    expect(html.includes(">audiobooks.downloaded<")).toBe(desktop);
    expect(html).toContain(">audiobooks.saved<");
    expect(html).not.toContain(">audiobooks.recent<");
    expect(html).not.toContain(">audiobooks.duration<");
  },
);

it("shows two books in the listening section and puts the overflow in the recent catalog", () => {
  function book(id: string, updatedAtMs?: number, completed = false): Audiobook {
    return {
      id,
      title: `Book ${id}`,
      author: null,
      narrator: null,
      coverUrl: null,
      chapters: [],
      saved: false,
      durationMs: 1000,
      progress:
        updatedAtMs === undefined
          ? null
          : { chapterId: "chapter", positionMs: 0, completed, updatedAtMs },
    };
  }

  Object.assign(session, {
    isDesktop: false,
    isAdmin: false,
    enabled: true,
    books: [
      book("unstarted"),
      book("older", 1),
      book("second", 5),
      book("completed", 2, true),
      book("overflow", 3),
      book("latest", 6),
      book("third", 4),
    ],
  });
  try {
    const html = renderToStaticMarkup(
      <QueryClientProvider client={new QueryClient()}>
        <AudiobooksPage />
      </QueryClientProvider>,
    );
    const sections = Array.from(
      html.matchAll(/<section\b[^>]*>(.*?)<\/section>/g),
      ([, section]) => {
        const title = section.match(/<h2[^>]*>(.*?)<\/h2>/)?.[1];
        const books = Array.from(section.matchAll(/>(Book [^<]+)<\/a>/g), ([, name]) => name);
        return [title, books];
      },
    );
    expect(sections).toEqual([
      ["audiobooks.continue", ["Book latest"]],
      ["audiobooks.listening", ["Book second", "Book third"]],
      ["audiobooks.catalog", ["Book overflow", "Book completed", "Book older", "Book unstarted"]],
    ]);
  } finally {
    session.books = [];
  }
});

it.each([
  { isDesktop: false, isAdmin: true, enabled: true, showsUpload: true },
  { isDesktop: false, isAdmin: false, enabled: true, showsUpload: false },
  { isDesktop: false, isAdmin: true, enabled: false, showsUpload: false },
  { isDesktop: true, isAdmin: true, enabled: true, showsUpload: false },
])("gates web uploads (desktop=$isDesktop, admin=$isAdmin, enabled=$enabled)", (test) => {
  Object.assign(session, test);
  const html = renderToStaticMarkup(
    <QueryClientProvider client={new QueryClient()}>
      <AudiobooksPage />
    </QueryClientProvider>,
  );
  expect(html.includes(">audiobooks.upload<")).toBe(test.showsUpload);
});
