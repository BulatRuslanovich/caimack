// SPDX-License-Identifier: AGPL-3.0-only
import assert from "node:assert/strict";
import {
  mkdtemp,
  mkdir,
  readdir,
  readFile,
  rm,
  writeFile,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout } from "node:timers/promises";
import { test } from "node:test";
import { Client } from "../app/client.mjs";
import { origin, serverOrigin } from "../app/server.mjs";
import { Storage } from "../app/storage.mjs";
import { Mirror, safeName } from "../app/sync.mjs";
import { fixture, track, user } from "../test-support/server.mjs";

async function waitFor(read) {
  for (let attempt = 0; attempt < 100; attempt++) {
    const result = await read();
    if (result) return result;
    await setTimeout(30);
  }
  throw new Error("Timed out waiting for desktop state");
}

async function context(t) {
  const dir = await mkdtemp(join(tmpdir(), "caimack-desktop-"));
  const folder = join(dir, "music");
  await mkdir(folder);
  const database = new Storage(join(dir, "data"));
  const service = await fixture();
  const jar = new Map();
  const cookies = {
    set: async (value) => jar.set(value.name, value),
    remove: async (_url, name) => jar.delete(name),
    get: async () => [...jar.values()],
    flushStore: async () => {},
  };
  const options = {
    chooseFolder: async () => folder,
    resetBrowser: async () => {},
    coverToJpeg: async () => null,
  };
  let client = new Client(database, cookies, options);
  const request = (path, body, method = "POST", headers) => {
    const url = new URL(path, origin);
    return client.handle(
      new Request(
        url,
        body === undefined
          ? { headers }
          : {
              method,
              headers: { "content-type": "application/json", ...headers },
              body: JSON.stringify(body),
            },
      ),
      url,
    );
  };
  t.after(async () => {
    await client.account?.close();
    await service.close();
    database.db.close();
    await rm(dir, { recursive: true, force: true });
  });
  assert.equal(
    (
      await request("/desktop/connection", {
        server: service.origin,
        allowHttp: true,
      })
    ).status,
    200,
  );
  assert.deepEqual(
    await (
      await request("/api/auth/login", {
        username: "tester",
        password: "test-password",
      })
    ).json(),
    user,
  );
  return {
    ...service,
    folder,
    database,
    request,
    client: () => client,
    restart: async () => {
      await client.account?.close();
      client = new Client(database, cookies, options);
    },
  };
}

test("year recap and unsaved mix survive offline restart with no downloads", async (t) => {
  const { request, state, restart, client } = await context(t);
  const path = "/api/me/year-recap";
  const recap = await (await request(path, {})).json();
  assert.equal(recap.story.firstTrack.id, track.id);
  const mix = "/api/playlists/" + recap.playlists[0].id;
  const detail = await (await request(mix)).json();
  await waitFor(() => client().account.catalog.cached(mix));
  state.online = false;
  await restart();
  assert.deepEqual(await (await request(path, {})).json(), recap);
  assert.deepEqual(await (await request(mix)).json(), detail);
  assert.equal(client().account.downloads.entries().length, 0);
});

test("offline lookup matches server limits and resolves distinct tracks in request order", async (t) => {
  const { client, request, state } = await context(t);
  const catalog = client().account.catalog;
  const second = {
    ...track,
    id: "c413da5a-6c2b-4d61-90c9-cc188375154b",
    title: "Second",
  };
  catalog.rememberTrack(track);
  catalog.rememberTrack(second);
  state.online = false;
  const lookup = (ids) => request("/api/tracks/lookup", { ids });
  const result = await lookup([second.id, user.id, track.id, second.id]);
  assert.deepEqual(
    (await result.json()).map((item) => item.id),
    [second.id, track.id],
  );
  assert.equal((await lookup(Array(501).fill(track.id))).status, 400);
  const search = await request("/api/search/tracks?q=second");
  assert.deepEqual(
    (await search.json()).items.map((item) => item.id),
    [second.id],
  );
  assert.deepEqual(
    catalog
      .view()
      .lists.tracks.map((item) => item.id)
      .sort(),
    [track.id, second.id].sort(),
  );
});

test("sync status counts pending actions without decoding them or rebuilding the catalog for playback signals", async (t) => {
  const { client, database } = await context(t);
  const { catalog } = client().account;
  catalog.accept({ tracks: [track] }, []);
  const initial = catalog.view();
  const event = { trackId: track.id, occurredAt: "2026-01-02T03:04:05Z" };
  for (let i = 0; i < 2; i++)
    catalog.mutation("POST", "/api/playback/signals", { events: [event] });
  assert.equal(catalog.view(), initial);
  assert.deepEqual(
    catalog.outbox().map((entry) => entry.payload),
    [event],
  );
  const entries = database.entries.bind(database);
  database.entries = (key) => {
    assert.notEqual(key, catalog.scope + "outbox:");
    return entries(key);
  };
  assert.equal(client().status().sync.pending, 1);
  database.entries = entries;
  catalog.mutation("POST", "/api/tracks/" + track.id + "/favorite", {});
  assert.notEqual(catalog.view(), initial);
  assert.equal(catalog.view().tracks.get(track.id).isFavorite, true);
  assert.equal(catalog.pendingCount, 2);
  catalog.accept(
    { tracks: [track] },
    catalog.outbox().map((entry) => entry.id),
  );
  assert.equal(catalog.pendingCount, 0);
});

for (const count of [1000, 100000]) {
  test(
    "idle status reuses the mirror index for " + count + " tracks",
    async (t) => {
      const { client, database, folder, request } = await context(t);
      const account = client().currentAccount();
      const mirror = new Mirror(database, account.scope, folder, "test");
      account.sync.mirror = mirror;
      const prefix = mirror.prefix + "file:audio:";
      let scans = 0;
      const entries = database.entries.bind(database);
      database.entries = (key) => {
        if (key !== prefix) return entries(key);
        scans++;
        return Array.from({ length: count }, (_, index) => [
          prefix + index,
          { size: 2 },
        ]);
      };
      const first = client().status();
      assert.equal(first.sync.size, 2 * count);
      assert.equal(Object.keys(first.localTracks).length, count);
      for (let i = 0; i < 6; i++) {
        const delta = await (
          await request("/desktop/status?revision=" + first.revision)
        ).json();
        assert.equal(delta.localTracks, undefined);
        assert.equal(delta.downloads, undefined);
        assert.ok(JSON.stringify(delta).length < 2000);
      }
      assert.equal(scans, 1);
      mirror.commit(
        "journal",
        "audio:new",
        { size: 5, path: "new.flac" },
        null,
      );
      const added = client().status(first.revision);
      assert.equal(added.sync.size, 2 * count + 5);
      assert.equal(added.localTracks.new, "original");
      mirror.retire("audio:new");
      assert.equal(client().status(added.revision).localTracks.new, undefined);
      account.sync.mirror = null;
      assert.deepEqual(client().status(first.revision).localTracks, {});
    },
  );
}

test("offline home preserves playable feed cards and falls back to downloads", async (t) => {
  const { request, client, restart, state } = await context(t);
  const home = async () => (await request("/desktop/offline-home")).json();
  assert.deepEqual((await home()).downloads, []);
  const song = { ...track, albumId: "album" };
  await request("/desktop/downloads", { tracks: [song] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.deepEqual(
    (await home()).downloads.map((item) => item.id),
    [song.id],
  );

  const catalog = client().account.catalog;
  const missing = { ...song, id: "missing", albumId: "other" };
  const playlist = "eeeeeee1-0000-4000-8000-000000000001";
  catalog.cache("/api/playlists/" + playlist, { tracks: [missing, song] });
  catalog.cache("/api/home/feed", {
    blocks: [
      { key: "daily", baseKey: "dailyMix", tracks: [missing, song] },
      {
        key: "recent",
        albums: [{ id: "other" }, { id: "album" }],
        playlists: [{ id: playlist }],
      },
      { key: "empty", tracks: [missing] },
    ],
  });
  state.online = false;
  await restart();
  assert.deepEqual(
    (await (await request("/desktop/local-radio")).json()).tracks.map(
      ({ track }) => track.id,
    ),
    [song.id],
  );
  const { blocks } = await home();
  assert.deepEqual(
    blocks.map((block) => block.key),
    ["daily", "recent"],
  );
  assert.deepEqual(blocks[0].tracks, [song]);
  assert.deepEqual(blocks[1].albums, [{ id: "album" }]);
  assert.deepEqual(blocks[1].playlists, [{ id: playlist }]);
  assert.deepEqual(
    (await (await request("/api/home/mixes/daily")).json()).tracks,
    [missing, song],
  );
  await request("/desktop/downloads/" + song.id, {});
  assert.deepEqual(await home(), { blocks: [], downloads: [], radio: [] });
});

test("individual download resumes by range and plays after a restart without the server", async (t) => {
  const { state, request, client, restart } = await context(t);
  state.interrupted = true;
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "failed");
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.deepEqual(state.streamRequests, [null, "bytes=4096-"]);
  await waitFor(() =>
    client().account.catalog.cached("/api/tracks/" + track.id + "/lyrics"),
  );
  state.online = false;
  await restart();
  const path = "/api/tracks/" + track.id;
  assert.deepEqual(await (await request("/api/auth/me")).json(), user);
  assert.equal(
    (await (await request("/api/tracks")).json()).items[0].id,
    track.id,
  );
  assert.equal((await (await request(path + "/lyrics")).json()).plain, "hello");
  const audio = await request(path + "/stream", undefined, undefined, {
    range: "bytes=0-11",
  });
  assert.equal(audio.status, 206);
  const tag = audio.headers.get("etag");
  assert.ok(tag);
  for (const [validator, status] of [
    [tag, 206],
    ['"previous"', 200],
  ]) {
    const resumed = await request(path + "/stream", undefined, undefined, {
      range: "bytes=44-",
      "if-range": validator,
    });
    assert.equal(resumed.status, status);
    assert.deepEqual(
      Buffer.from(await resumed.arrayBuffer()),
      state.wave.subarray(status === 206 ? 44 : 0),
    );
  }
  assert.deepEqual(
    Buffer.from(await audio.arrayBuffer()),
    state.wave.subarray(0, 12),
  );
  assert.equal(
    (
      await request(path + "/stream", undefined, undefined, {
        range: "bytes=999999-",
      })
    ).status,
    416,
  );
  assert.equal(
    (await request("/desktop/downloads/" + track.id, {})).status,
    200,
  );
  assert.equal(client().status().downloads.length, 0);
});

test("popular search serves the last library ranking when the server is offline", async (t) => {
  const { state, request, client, restart } = await context(t);
  const path = "/api/search/popular";
  const popular = await (await request(path)).json();
  assert.equal(popular.tracks[0].id, track.id);
  await waitFor(() => client().account.catalog.cached(path));
  state.online = false;
  await restart();
  assert.deepEqual(await (await request(path)).json(), popular);
});

test("a downloaded original cannot shadow a replacement with the same ID", async (t) => {
  const { state, request, client } = await context(t);
  const old = { ...track, mediaVersion: "a".repeat(64) };
  await request("/desktop/downloads", { tracks: [old] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  const path = "/api/tracks/" + track.id + "/stream?v=";
  const previous = Buffer.from(state.wave);
  state.wave[45] = 123;
  const fresh = await request(path + "b".repeat(64));
  assert.deepEqual(Buffer.from(await fresh.arrayBuffer()), state.wave);
  state.online = false;
  const offline = await request(path + old.mediaVersion);
  assert.deepEqual(Buffer.from(await offline.arrayBuffer()), previous);
});

test("downloads the original immediately when HLS would not save bandwidth", async (t) => {
  const { state, request, client } = await context(t);
  state.quality = "Normal";
  state.hlsStatuses = ["original"];
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.equal(state.masterRequests, 1);
  assert.equal(client().status().localTracks[track.id], "original");
});

test("retries a pending HLS download and cancels the wait on removal", async (t) => {
  const { state, request, client } = await context(t);
  state.quality = "Normal";
  state.hlsStatuses = ["busy"];
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => state.masterRequests === 1);
  await request("/desktop/downloads/" + track.id, {});
  state.hlsStatuses = ["preparing"];
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.equal(state.masterRequests, 3);
  assert.equal(client().status().localTracks[track.id], "hls");
});

for (const prefix of ["", "c".repeat(64) + "/"]) {
  test(
    "individual downloads preserve a " +
      (prefix ? "versioned" : "legacy") +
      " HLS rendition",
    async (t) => {
      const { state, request, client } = await context(t);
      state.quality = "Normal";
      state.hlsPrefix = prefix;
      await request("/desktop/downloads", { tracks: [track] });
      await waitFor(
        () => client().status().downloads[0]?.status === "complete",
      );
      assert.equal(client().status().localTracks[track.id], "hls");
      state.online = false;
      const base = "/api/tracks/" + track.id + "/hls/";
      const master = await request(base + "master.m3u8?maxQuality=Low");
      assert.ok((await master.text()).includes(prefix + "normal/index.m3u8"));
      const playlist = await request(base + prefix + "normal/index.m3u8");
      assert.match(await playlist.text(), /URI="media.m4s"/);
      const segment = await request(
        base + prefix + "normal/media.m4s",
        undefined,
        undefined,
        { range: "bytes=44-50" },
      );
      assert.equal(segment.status, 206);
      assert.deepEqual(
        Buffer.from(await segment.arrayBuffer()),
        state.wave.subarray(44, 51),
      );
    },
  );
}

test("sync publishes vectors only when the server confirms the snapshot version", async (t) => {
  const { state, request, client, folder } = await context(t);
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  const run = async () => {
    await request("/desktop/sync/run", {});
    await waitFor(() => !client().status().sync.running);
    assert.equal(client().status().sync.error, null);
    return client().account.sync.mirror.item("vectors")?.version;
  };
  const initial = state.vectorVersion;
  assert.equal(await run(), initial);
  const vectors = join(
    folder,
    (await readdir(folder))[0],
    ".caimack",
    "vectors.json",
  );
  const original = await readFile(vectors, "utf8");
  const next = "b".repeat(64);
  state.vectorVersion = next;
  state.vectorItems = [{ trackId: track.id }];
  state.vectorStatus = 412;
  state.vectorEtag = "c".repeat(64);
  assert.equal(await run(), initial);
  state.vectorStatus = 200;
  assert.equal(await run(), initial);
  state.vectorEtag = null;
  assert.equal(await run(), initial);
  assert.equal(await readFile(vectors, "utf8"), original);
  state.vectorEtag = next;
  assert.equal(await run(), next);
  assert.deepEqual(
    JSON.parse(await readFile(vectors, "utf8")).items,
    state.vectorItems,
  );
  assert.equal(await run(), next);
  assert.deepEqual(state.vectorRequests, [initial, next, next, next, next]);
});

test("sync exports a verified mirror, patches tags and replays durable changes once", async (t) => {
  const { state, request, client, folder, restart } = await context(t);
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  const run = async () => {
    await request("/desktop/sync/run", {});
    await waitFor(() => !client().status().sync.running);
    return client().status().sync;
  };
  assert.equal((await run()).error, null);
  assert.equal(client().status().localTracks[track.id], "original");
  const mirrorRoot = join(folder, (await readdir(folder))[0]);
  const album = join(mirrorRoot, "Test Artist", "Singles");
  const name = "Offline Track [ccccccc3]";
  const media = join(album, name + ".mp3");
  assert.match(await readFile(media, "utf8"), /^first/);
  assert.match(
    await readFile(join(album, name + ".lrc"), "utf8"),
    /\[00:00\.10\]hello/,
  );
  assert.equal(
    JSON.parse(
      await readFile(join(mirrorRoot, ".caimack", "vectors.json"), "utf8"),
    ).items.length,
    0,
  );
  await writeFile(join(album, "independent.txt"), "keep me");
  state.tag = "new tags";
  assert.equal((await run()).error, null);
  assert.match(await readFile(media, "utf8"), /^new tags/);
  assert.deepEqual(state.audioRequests, [null]);

  state.online = false;
  assert.equal(
    (await request("/api/tracks/" + track.id + "/favorite", {})).status,
    204,
  );
  assert.equal(client().status().sync.pending, 1);
  await restart();
  assert.equal(
    (await (await request("/api/favorites")).json()).items[0].id,
    track.id,
  );
  state.online = true;
  state.loseReceipt = true;
  assert.ok((await run()).error);
  assert.equal(client().status().sync.pending, 1);
  assert.equal(state.actions.size, 1);
  assert.equal((await run()).error, null);
  assert.equal(client().status().sync.pending, 0);
  assert.equal(state.actions.size, 1);
  assert.equal(state.favorite, true);

  state.malformed = true;
  assert.match((await run()).error, /manifest/);
  assert.match(await readFile(media, "utf8"), /new tags/);
  state.present = false;
  state.malformed = false;
  for (const failure of ["disconnect", "incomplete-json"]) {
    state.truncated = failure;
    assert.ok((await run()).error);
    assert.match(await readFile(media, "utf8"), /new tags/);
    assert.equal(client().status().localTracks[track.id], "original");
  }
  state.truncated = false;
  assert.equal((await run()).error, null);
  await assert.rejects(readFile(media), { code: "ENOENT" });
  assert.equal(
    await readFile(join(album, "independent.txt"), "utf8"),
    "keep me",
  );
});

test("cross-platform file names and server origins are constrained", () => {
  assert.equal(safeName("CON.txt"), "_CON.txt");
  assert.equal(safeName("../Some:*Title"), "_Some__Title");
  assert.throws(() => serverOrigin("http://example.com", false));
  assert.throws(() => serverOrigin("https://user@example.com", false));
  assert.throws(() => serverOrigin("https://example.com/nested", false));
  assert.equal(
    serverOrigin("https://example.com", false),
    "https://example.com",
  );
});

test("artist pages and top tracks keep snapshot order across guest credits", async (t) => {
  const { client } = await context(t);
  const catalog = client().account.catalog;
  const path = "/api/artists/" + track.artistId;
  const read = (suffix, query) =>
    catalog.read(path + suffix, new URLSearchParams(query), "GET");
  const hit = {
    ...track,
    title: "Zulu",
    trackNumber: 9,
    artistId: "other",
    artists: [{ id: track.artistId }],
  };
  const second = { ...track, id: "second", title: "Alpha", trackNumber: 1 };
  catalog.accept(
    {
      artists: [{ id: track.artistId }],
      tracks: [hit, { ...track, id: "unrelated", artistId: "other" }, second],
    },
    [],
  );
  assert.deepEqual(read("/top-tracks", { limit: 1 }), [hit]);
  assert.deepEqual(read("", { pageSize: 1 }).tracks.items, [hit]);
  assert.deepEqual(read("", { pageSize: 1, page: 2 }).tracks.items, [second]);
});

test("offline waveforms stay with the audio version they describe", async (t) => {
  const { client } = await context(t);
  const catalog = client().account.catalog;
  const path = "/api/tracks/" + track.id + "/waveform";
  const read = (mediaVersion) =>
    catalog.read(path, new URLSearchParams({ v: "4", mediaVersion }), "GET");
  const old = { peaks: [21], version: 4 };
  catalog.cache(path, old);
  catalog.cache(path + "?mediaVersion=old", old);
  assert.deepEqual(read("old"), old);
  catalog.accept(
    { tracks: [{ ...track, mediaVersion: "old" }], detailsRevision: "first" },
    [],
  );
  catalog.db.set(catalog.detailPrefix("first") + "waveform:" + track.id, old);
  assert.deepEqual(read("new").peaks, []);
  catalog.accept({ tracks: [{ ...track, mediaVersion: "new" }] }, []);
  assert.deepEqual(read("new").peaks, []);
  catalog.cache(path + "?mediaVersion=new", { peaks: [78], version: 4 });
  assert.deepEqual(read("new").peaks, [78]);
});

test("forwards the upload filename and returns structured failures", async (t) => {
  const { client } = await context(t);
  const url = new URL("/api/tracks/upload", origin);
  const fileName = "Песня - Song.mp3";
  const request = new Request(url, {
    method: "POST",
    headers: {
      "content-type": "audio/mpeg",
      "x-file-name": encodeURIComponent(fileName),
    },
    body: new Uint8Array([1, 2, 3]),
  });
  const response = await client().handle(request, url);
  assert.equal(response.status, 409);
  assert.deepEqual(await response.json(), {
    uploaded: [],
    failed: [{ fileName, code: "conflict", reason: "Already in library" }],
  });
});
