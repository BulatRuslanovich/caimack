// SPDX-License-Identifier: AGPL-3.0-only
import { readFileSync } from "node:fs";
import { runInNewContext } from "node:vm";
import { expect, it, vi } from "vitest";

const source = readFileSync(new URL("../../public/sw.js", import.meta.url), "utf8");
function environment() {
  const entries = new Map<string, { bytes: number }>();
  const cache = { match: vi.fn(async () => new Response("old")), put: vi.fn(async () => {}) };
  const fetch = vi.fn(async () => new Response("new"));
  const api = runInNewContext(
    `${source}
    putEntry=async(entry)=>entries.set(entry.url,entry);
    getEntry=async(url)=>entries.get(url);
    allEntries=async()=>[...entries.values()];
    touch=async()=>{};
    ({data,store,playlist,segment,total:()=>totalBytes})`,
    {
      self: { location: { search: "" }, addEventListener() {} },
      caches: { open: async () => cache },
      fetch,
      entries,
      Response,
      Request,
      URL,
      Date,
    },
  );
  return { api, cache, fetch };
}
it("returns fresh API data online, rather than the previous polling status", async () => {
  const { api, cache } = environment();
  const pending: Promise<unknown>[] = [];
  const response = await api.data(
    { waitUntil: (work: Promise<unknown>) => pending.push(work) },
    new Request("https://music.test/api/tracks"),
  );
  expect(await response.text()).toBe("new");
  await Promise.all(pending);
  expect(cache.put).toHaveBeenCalled();
});
it("uses the saved catalog only on network failure, not on authorization failure", async () => {
  const { api, fetch } = environment();
  fetch.mockRejectedValueOnce(new TypeError("offline"));
  expect(await (await api.data({}, "catalog")).text()).toBe("old");
  fetch.mockResolvedValueOnce(new Response("unauthorized", { status: 401 }));
  expect((await api.data({}, "catalog")).status).toBe(401);
});
it("counts replacement and concurrent HLS writes exactly once", async () => {
  const { api, cache } = environment();
  const first = new Request("https://music.test/one");
  await api.store(cache, first, new Response("a".repeat(100)), "track");
  expect(api.total()).toBe(100);
  await Promise.all([
    api.store(cache, first, new Response("b".repeat(80)), "track"),
    api.store(cache, new Request("https://music.test/two"), new Response("c".repeat(40)), "track"),
  ]);
  expect(api.total()).toBe(120);
});

it("revalidates playlists and legacy media before falling back to offline data", async () => {
  const { api, fetch } = environment();
  const event = { waitUntil: vi.fn() };
  for (const [load, path] of [
    [api.playlist, "master.m3u8"],
    [api.playlist, "low/index.m3u8"],
    [api.segment, "low/media.m4s"],
  ]) {
    const request = new Request("https://music.test/api/tracks/abc/hls/" + path);
    fetch.mockResolvedValueOnce(new Response("changed", { status: 404 }));
    expect((await load(event, request, "abc")).status).toBe(404);
    expect(fetch).toHaveBeenLastCalledWith(request, { cache: "no-cache" });
    fetch.mockRejectedValueOnce(new TypeError("offline"));
    expect(await (await load(event, request, "abc")).text()).toBe("old");
  }
  const master = new Request("https://music.test/api/tracks/abc/hls/master.m3u8");
  expect(await (await api.playlist(event, master, "abc")).text()).toBe("new");
});

it("keys HLS byte ranges by rendition version and respects If-Range", async () => {
  const { api, cache, fetch } = environment();
  const event = { waitUntil: vi.fn() };
  const path = "https://music.test/api/tracks/abc/hls/" + "a".repeat(64) + "/low/media.m4s";
  const index = new Request(new URL("index.m3u8", path));
  expect(await (await api.playlist(event, index, "abc")).text()).toBe("old");
  const request = new Request(path, { headers: { Range: "bytes=1-3" } });
  const result = await api.segment(event, request, "abc");
  expect(result.status).toBe(206);
  expect(cache.match).toHaveBeenCalledWith(path + "?range=bytes%3D1-3", { ignoreVary: true });
  expect(fetch).not.toHaveBeenCalled();
  request.headers.set("If-Range", '"different"');
  expect((await api.segment(event, request, "abc")).status).toBe(200);
  expect(fetch).toHaveBeenCalledOnce();
});
