// SPDX-License-Identifier: AGPL-3.0-only

import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { expect, it, vi } from "vitest";

const source = readFileSync(new URL("../../public/sw.js", import.meta.url), "utf8");
const origin = "https://music.test";
function worker(hasDownloads = true) {
  const entries = new Map<string, Response>();
  const listeners = new Map<string, (event: unknown) => void>();
  const assets = {
    put: vi.fn(async (key: Request, response: Response) => {
      entries.set(key.url, response);
    }),
    match: async (key: Request) => entries.get(key.url)?.clone(),
    keys: async () => [...entries.keys()].map((url) => new Request(url)),
    delete: async (key: Request) => entries.delete(key.url),
  };
  const open = vi.fn(async (name: string) => {
    if (name === "caimack-shell-v1")
      return {
        keys: async () => [new Request(origin + "/audiobooks/b")],
        match: async () => new Response('<script src="/_next/static/book.js"></script>'),
      };
    if (name === "caimack-audiobooks-v1")
      return { keys: async () => [new Request(origin + "/__caimack/audiobooks/user/b/book")] };
    return assets;
  });
  const fetch = vi.fn(async () => new Response("chunk"));
  runInNewContext(source + "\nENTRY_BUDGET[ASSET_CACHE]=1;", {
    self: {
      location: { origin, search: "" },
      clients: { matchAll: async () => [{ id: "old" }, { id: "new" }] },
      addEventListener: (name: string, handler: (event: unknown) => void) =>
        listeners.set(name, handler),
    },
    caches: { open, has: async () => hasDownloads },
    fetch,
    URL,
    Request,
    Response,
  });
  async function load(name: string, clientId = "") {
    const pending: Promise<unknown>[] = [];
    let response!: Promise<Response>;
    listeners.get("fetch")!({
      clientId,
      request: new Request(origin + "/_next/static/" + name + ".js"),
      respondWith: (work: Promise<Response>) => {
        response = work;
      },
      waitUntil: (work: Promise<unknown>) => pending.push(work),
    });
    const result = await response;
    await Promise.all(pending);
    return result.text();
  }
  return { load, open, fetch, assets, entries };
}
it.each(["open", "put"])("serves network bytes on %s failure", async (which) => {
  const { load, open, fetch, assets } = worker();
  (which === "open" ? open : assets.put).mockRejectedValueOnce(
    new DOMException("full", "QuotaExceededError"),
  );
  expect(await load("sample")).toBe("chunk");
  expect(fetch).toHaveBeenCalledOnce();
});
it("trims music assets without creating an audiobook cache", async () => {
  const { load, open, entries } = worker(false);
  await load("unused");
  await load("recent");
  expect(open).not.toHaveBeenCalledWith("caimack-audiobooks-v1");
  expect(entries.size).toBe(1);
});

it("evicts old unused chunks while retaining live builds and offline books", async () => {
  const { load, fetch, entries } = worker();
  await load("book");
  await load("old", "old");
  await load("unused");
  await load("new", "new");
  await load("recent");
  expect(entries.size).toBe(4);
  fetch.mockRejectedValue(new Error("offline"));
  for (const name of ["book", "old", "new", "recent"]) expect(await load(name)).toBe("chunk");
});
