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
import { download, fileInfo } from "../app/files.mjs";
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

test("recent API responses replace connectivity probes without blocking recovery", async (t) => {
  const { client, request } = await context(t);
  const app = client();
  t.mock.timers.enable({ apis: ["Date"], now: Date.now() });
  const probe = t.mock.method(app, "probe");
  const tick = async () => {
    t.mock.timers.tick(12_000);
    app.tick();
    await app.probeWork;
  };
  for (let i = 0; i < 5; i++) {
    await (await request("/api/config", undefined, "GET")).json();
    await tick();
  }
  assert.equal(probe.mock.callCount(), 0);
  await tick();
  await tick();
  assert.equal(probe.mock.callCount(), 1);
  app.markOnline(false);
  await tick();
  assert.equal(app.online, true);
  assert.equal(probe.mock.callCount(), 2);
});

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
      assert.equal(added.localTracks.new.source, "original");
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

test("insufficient space preserves the saved prefix without requesting audio", async (t) => {
  const { folder } = await context(t);
  const file = join(folder, "track.part");
  await writeFile(file, "prefix");
  await assert.rejects(
    download(() => assert.fail("unexpected request"), file, {
      etag: '"original"',
      total: Number.MAX_SAFE_INTEGER,
      exact: true,
    }),
    { code: "ENOSPC" },
  );
  assert.equal(await readFile(file, "utf8"), "prefix");
});

test("a transient failure resumes on the online tick after restart and backoff", async (t) => {
  const { state, request, client, restart } = await context(t);
  state.interrupted = true;
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "failed");
  const retryAt = client().account.downloads.item(track.id).retryAt;
  assert.ok(retryAt > Date.now());
  await restart();
  client().markOnline(true);
  assert.equal(client().account.downloads.jobs.size, 0);
  t.mock.method(Date, "now", () => retryAt + 1);
  client().account.downloads.pump();
  client().account.downloads.pump();
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.deepEqual(state.streamRequests, [null, "bytes=4096-"]);
  assert.equal(client().account.downloads.item(track.id).retryAt, null);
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

for (const hls of [false, true]) {
  test(
    "a truncated " +
      (hls ? "segment" : "original") +
      " can be downloaded again",
    async (t) => {
      const { state, request, client, restart } = await context(t);
      state.quality = hls ? "Normal" : "Original";
      const add = async () => {
        await request("/desktop/downloads", { tracks: [track] });
        await waitFor(
          () => client().status().downloads[0]?.status === "complete",
        );
      };
      await add();
      const file = join(
        client().account.downloads.path(track.id),
        hls ? "hls/media.m4s" : "original",
      );
      await writeFile(file, state.wave.subarray(0, 10));
      await restart();
      const path =
        "/api/tracks/" +
        track.id +
        (hls ? "/hls/" + state.hlsPrefix + "normal/media.m4s" : "/stream");
      const audio = await request(path);
      assert.ok(Buffer.from(await audio.arrayBuffer()).equals(state.wave));
      assert.equal(client().status().downloads[0].status, "failed");
      assert.equal(client().status().localTracks[track.id], undefined);
      await add();
      assert.ok((await readFile(file)).equals(state.wave));
    },
  );
}

test("repairing a missing playlist keeps its intact HLS segments", async (t) => {
  const { state, request, client } = await context(t);
  state.quality = "Normal";
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  const playlist = join(
    client().account.downloads.path(track.id),
    "hls/playlist.m3u8",
  );
  await rm(playlist);
  const master = await request("/api/tracks/" + track.id + "/hls/master.m3u8");
  await master.body?.cancel();
  assert.equal(client().status().downloads[0].status, "failed");
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.match(await readFile(playlist, "utf8"), /#EXT-X-ENDLIST/);
  assert.deepEqual(state.streamRequests, [null]);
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
  assert.equal(client().status().localTracks[track.id].source, "original");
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
  assert.equal(client().status().localTracks[track.id].source, "hls");
});

test("individual downloads preserve a versioned HLS rendition", async (t) => {
  const { state, request, client } = await context(t);
  state.quality = "Normal";
  const prefix = state.hlsPrefix;
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.equal(client().status().localTracks[track.id].source, "hls");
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
});

test("sync publishes vectors only when the server confirms the snapshot version", async (t) => {
  const { state, request, client, folder } = await context(t);
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  const run = async (conflict = false) => {
    await request("/desktop/sync/run", {});
    await waitFor(() => !client().status().sync.running);
    const error = client().status().sync.error;
    if (conflict) assert.match(error, /Vector revision/);
    else assert.equal(error, null);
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
  state.catalogRevision = "c2";
  state.vectorVersion = next;
  state.vectorItems = [{ trackId: track.id }];
  state.vectorStatus = 412;
  state.vectorEtag = "c".repeat(64);
  assert.equal(await run(true), initial);
  state.vectorStatus = 200;
  assert.equal(await run(true), initial);
  state.vectorEtag = null;
  assert.equal(await run(true), initial);
  assert.equal(await readFile(vectors, "utf8"), original);
  state.vectorEtag = next;
  assert.equal(await run(), next);
  assert.deepEqual(
    JSON.parse(await readFile(vectors, "utf8")).items,
    state.vectorItems,
  );
  assert.equal(await run(), next);
  assert.deepEqual(state.vectorRequests, [initial, ...Array(7).fill(next)]);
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
  assert.equal(client().status().localTracks[track.id].source, "original");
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
  const first = client().status();
  state.tag = "new tags";
  state.catalogRevision = "c2";
  assert.equal((await run()).error, null);
  assert.match(await readFile(media, "utf8"), /^new tags/);
  const updated = client().status(first.revision);
  assert.notEqual(
    updated.localTracks[track.id].version,
    first.localTracks[track.id].version,
  );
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

  state.catalogRevision = "c3";
  state.malformed = true;
  assert.match((await run()).error, /manifest/);
  assert.match(await readFile(media, "utf8"), /new tags/);
  state.present = false;
  state.malformed = false;
  for (const failure of ["disconnect", "incomplete-json"]) {
    state.truncated = failure;
    assert.ok((await run()).error);
    assert.match(await readFile(media, "utf8"), /new tags/);
    assert.equal(client().status().localTracks[track.id].source, "original");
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

async function syncFixture(t) {
  const ctx = await context(t);
  const { request, client, state } = ctx;
  state.gzip = true;
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  const run = async (repair = false) => {
    state.routes.length = 0;
    await request("/desktop/sync/run", { repair });
    await client().account.sync.work;
    return client().status().sync;
  };
  // Cut the connection only when the prefix is on disk. A fixed delay could
  // leave a zero-byte file and silently exercise a fresh download instead.
  const interruptAudio = async () => {
    const cut = Promise.withResolvers();
    state.cutAudio = cut.promise;
    const [interrupted] = await Promise.all([
      run(),
      waitFor(async () => {
        const mirror = client().account.sync.mirror;
        const key = mirror?.db.get(mirror.prefix + "partial:audio:" + track.id);
        if (!key) return false;
        const part = await mirror.partial(key);
        return (await fileInfo(part))?.size === 8;
      }).finally(cut.resolve),
    ]);
    assert.ok(interrupted.error);
  };
  return { ...ctx, run, interruptAudio };
}

test("sync imports verified private originals without sharing an editable file", async (t) => {
  const { client, request, state, original } = await context(t);
  state.wave = original();
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  await request("/desktop/sync/run", {});
  await client().account.sync.work;
  assert.equal(client().status().sync.error, null);
  assert.deepEqual(state.audioRequests, []);
  const mirror = client().account.sync.mirror;
  const file = await mirror.existing(mirror.item("audio:" + track.id));
  assert.deepEqual(await readFile(file.path), original());
  await writeFile(file.path, "changed");
  const response = await request("/api/tracks/" + track.id + "/stream");
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), original());
  assert.equal(state.streamRequests.length, 1);
  assert.equal(client().status().sync.size, 0);
});

test("sync rejects a damaged private original even when its length matches", async (t) => {
  const { client, request, state, original } = await context(t);
  state.wave = original();
  state.wave[0] ^= 1;
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  await request("/desktop/sync/folder", {});
  await request("/desktop/sync/config", { enabled: true });
  await request("/desktop/sync/run", {});
  await client().account.sync.work;
  assert.equal(client().status().sync.error, null);
  assert.deepEqual(state.audioRequests, [null]);
  const response = await request("/api/tracks/" + track.id + "/stream");
  assert.deepEqual(Buffer.from(await response.arrayBuffer()), original());
});

test("disabled sync reuses retained originals until a file is lost", async (t) => {
  const { run, client, request, state, restart, original } =
    await syncFixture(t);
  assert.equal((await run()).error, null);
  await request("/desktop/sync/config", { enabled: false });
  await restart();
  const account = client().currentAccount();
  const version = client().status().localTracks[track.id].version;
  const saved = { ...track, mediaVersion: version };
  await account.addDownloads([saved], "Normal", true);
  await request("/desktop/downloads", { tracks: [saved] });
  assert.deepEqual(client().status().downloads, []);
  const stream = "/api/tracks/" + track.id + "/stream?v=" + version;
  assert.deepEqual(
    Buffer.from(await (await request(stream)).arrayBuffer()),
    original(),
  );
  assert.equal(state.streamRequests.length, 0);
  const mirror = account.sync.mirror;
  const file = await mirror.existing(mirror.item("audio:" + track.id));
  await rm(file.path);
  const before = client().status();
  await request(stream);
  assert.equal(
    client().status(before.revision).localTracks[track.id],
    undefined,
  );
  await request("/desktop/downloads", { tracks: [saved] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  assert.equal(state.streamRequests.length, 2);
});

test("account settings override an older library snapshot after an offline restart", async (t) => {
  const { run, state, request, restart } = await syncFixture(t);
  assert.equal((await run()).error, null);
  const path = "/api/me/settings";
  state.quality = "Normal";
  assert.equal((await (await request(path)).json()).quality, "Normal");
  const saved = await request(path, { quality: "Low" }, "PUT");
  assert.equal((await saved.json()).quality, "Low");
  state.online = false;
  await restart();
  assert.equal((await (await request(path)).json()).quality, "Low");
  assert.equal(
    (await request(path, { quality: "Original" }, "PUT")).status,
    503,
  );
});

test("idle status, state-only updates and recovery preserve local detail and audio", async (t) => {
  const { run, state, client, restart } = await syncFixture(t);
  state.headerRevision = "actual";
  const first = await run();
  assert.equal(first.error, null);
  assert.ok(first.wire < first.decoded);
  state.catalogRevision = state.headerRevision;
  const mirror = client().account.sync.mirror;
  const catalog = join(mirror.root, ".caimack", "library.json");
  const original = JSON.parse(await readFile(catalog));
  state.traffic.length = 0;
  for (let i = 0; i < 96; i++) {
    const idle = await run();
    assert.equal(idle.error, null);
    assert.deepEqual(state.routes, ["/api/sync/status"]);
    assert.equal(idle.lastAt, first.lastAt);
  }
  assert.equal(state.traffic.length, 96);
  assert.ok(state.traffic.reduce((s, r) => s + r.wire, 0) <= 96 * 1024);
  state.favorite = true;
  state.stateRevision = "s2";
  state.playlists = [{ id: user.id, name: "New", trackCount: 1 }];
  state.playlistTracks = { [user.id]: [track.id] };
  assert.equal((await run()).error, null);
  assert.deepEqual(state.routes, ["/api/sync/status", "/api/sync/state"]);
  const updated = JSON.parse(await readFile(catalog));
  assert.equal(updated.tracks[0].isFavorite, true);
  assert.deepEqual(updated.lyrics, original.lyrics);
  assert.deepEqual(updated.waveforms, original.waveforms);
  assert.match(
    await readFile(join(mirror.root, "New [bbbbbbb2].m3u8"), "utf8"),
    /Offline Track/,
  );
  await restart();
  assert.equal(
    client().currentAccount().catalog.snapshot.tracks[0].isFavorite,
    true,
  );
  state.stateRevision = "s3";
  state.override = { favoriteIds: ["unknown"] };
  assert.ok((await run()).error);
  assert.deepEqual(JSON.parse(await readFile(catalog)), updated);
  state.override = { feed: undefined };
  assert.ok((await run()).error);
  state.override = {};
  state.conflict = true;
  state.headerRevision = null;
  assert.equal((await run()).error, null);
  assert.deepEqual(state.routes, [
    "/api/sync/status",
    "/api/sync/state",
    "/api/sync/status",
    "/api/sync/snapshot",
  ]);
  assert.equal(state.audioRequests.length, 1);
  assert.equal((await run(true)).error, null);
  assert.deepEqual(state.routes, ["/api/sync/status", "/api/sync/snapshot"]);
});

test("a verified download also replaces an interrupted export without another transfer", async (t) => {
  const { client, request, state, original, run, interruptAudio } =
    await syncFixture(t);
  await interruptAudio();
  await request("/desktop/sync/config", { enabled: false });
  state.wave = original();
  await request("/desktop/downloads", { tracks: [track] });
  await waitFor(() => client().status().downloads[0]?.status === "complete");
  await request("/desktop/sync/config", { enabled: true });
  const { sync, catalog } = client().account;
  const estimate = await sync.estimate(
    sync.mirror,
    catalog.snapshot,
    new AbortController().signal,
  );
  assert.equal(estimate.count, 0);
  assert.equal(estimate.bytes, 0);
  assert.equal((await run()).error, null);
  assert.deepEqual(state.audioRequests, [null]);
  assert.equal(state.streamRequests.length, 1);
});

test("incomplete audio resumes by range from the accepted catalog without a second snapshot", async (t) => {
  const { run, state, restart, client, interruptAudio } = await syncFixture(t);
  await interruptAudio();
  assert.ok(client().account.sync.retryAt > Date.now());
  await restart();
  assert.equal((await run()).error, null);
  assert.equal(client().account.sync.retryAt, 0);
  assert.deepEqual(state.audioRequests, [null, "bytes=8-"]);
  assert.ok(!state.routes.includes("/api/sync/snapshot"));
  const mirror = client().account.sync.mirror;
  await rm(join(mirror.root, mirror.item("audio:" + track.id).path));
  assert.equal((await run()).error, null);
  assert.equal(state.audioRequests.length, 3);
  assert.ok(!state.routes.includes("/api/sync/snapshot"));
});

for (const mode of ["rejectRange", "corruptPrefix", "corruptComplete"]) {
  test("sync recovers in one pass from " + mode, async (t) => {
    const { run, state, client, restart, interruptAudio } =
      await syncFixture(t);
    await interruptAudio();
    const mirror = client().account.sync.mirror;
    const index = "audio:" + track.id;
    const part = await mirror.partial(
      mirror.db.get(mirror.prefix + "partial:" + index),
    );
    const expected = "firststable encoded music data";
    if (mode === "rejectRange") state.rejectRange = true;
    else
      await writeFile(
        part,
        Buffer.alloc(mode === "corruptPrefix" ? 8 : expected.length),
      );
    await restart();
    assert.equal((await run()).error, null);
    assert.deepEqual(
      state.audioRequests,
      mode === "corruptComplete" ? [null, null] : [null, "bytes=8-", null],
    );
    const saved = client().account.sync.mirror;
    assert.equal(
      await readFile(join(saved.root, saved.item(index).path), "utf8"),
      expected,
    );
    assert.ok(!state.routes.includes("/api/sync/snapshot"));
  });
}

test("invalid status, revisions and gzip do not replace the catalog or trigger a fallback", async (t) => {
  const { run, state, client, request } = await syncFixture(t);
  assert.equal((await run()).error, null);
  const snapshot = client().account.catalog.snapshot;
  for (const status of [401, 403, 404, 405, 429, 500, 503]) {
    state.statusCode = status;
    assert.ok((await run()).error);
    assert.ok(!state.routes.includes("/api/sync/identity"));
    assert.ok(!state.routes.includes("/api/sync/snapshot"));
  }
  state.statusCode = 200;
  state.catalogRevision = "c2";
  state.noHeaders = true;
  assert.ok((await run()).error);
  state.noHeaders = false;
  state.badGzip = true;
  assert.ok((await run()).error);
  state.badGzip = false;
  assert.equal(client().account.catalog.snapshot, snapshot);
  state.serverId = track.id;
  client().account.catalog.mutation(
    "POST",
    "/api/tracks/" + track.id + "/favorite",
    {},
  );
  assert.ok((await run()).error);
  assert.deepEqual(state.routes, ["/api/sync/status"]);
  assert.equal(
    (await request("/desktop/sync/config", { remote: true })).status,
    409,
  );
});

test("confirmed changes survive a failed state read without resending actions", async (t) => {
  const { run, state, client, restart } = await syncFixture(t);
  assert.equal((await run()).error, null);
  client().account.catalog.mutation(
    "POST",
    "/api/tracks/" + track.id + "/favorite",
    {},
  );
  state.override = { recent: null };
  assert.ok((await run()).error);
  assert.deepEqual(state.routes, [
    "/api/sync/status",
    "/api/sync/actions",
    "/api/sync/status",
    "/api/sync/state",
  ]);
  await restart();
  assert.equal(
    client().currentAccount().catalog.view().tracks.get(track.id).isFavorite,
    true,
  );
  state.override = {};
  assert.equal((await run()).error, null);
  assert.deepEqual(state.routes, ["/api/sync/status", "/api/sync/state"]);
  assert.equal(client().account.catalog.pendingCount, 0);
});

test("sync refresh checks redirects and ownership before rotating the shared session", async (t) => {
  const { run, state, client, restart } = await syncFixture(t);
  assert.equal((await run()).error, null);
  state.statusCode = 401;
  for (const [mode, pattern] of [
    ["redirect", /redirected/],
    ["other", /another account/],
    ["busy", /429/],
  ]) {
    state.refresh = mode;
    assert.match((await run()).error, pattern);
    assert.deepEqual(state.routes, ["/api/sync/status", "/api/auth/refresh"]);
  }
  const retry = client().account.sync.retryAt;
  assert.ok(retry > Date.now() + 110_000);
  await restart();
  const sync = client().account.sync;
  assert.equal(sync.retryAt, retry);
  sync.start(false, true);
  assert.equal(sync.work, null);
  state.statusCode = 200;
  assert.equal((await run()).error, null);
  assert.equal(sync.retryAt, 0);
});

for (const mode of ["badRange", "badVersion", "ignoreRange"]) {
  test(
    "resume handles " + mode + " without publishing corrupt audio",
    async (t) => {
      const { run, state, client, interruptAudio } = await syncFixture(t);
      await interruptAudio();
      state[mode] = true;
      const resumed = await run();
      const mirror = client().account.sync.mirror;
      if (mode !== "ignoreRange") {
        assert.ok(resumed.error);
        assert.equal(mirror.item("audio:" + track.id) == null, true);
        state[mode] = false;
        assert.equal((await run()).error, null);
      } else assert.equal(resumed.error, null);
      assert.equal(state.audioRequests[1], "bytes=8-");
      const file = mirror.item("audio:" + track.id);
      assert.equal(
        (await readFile(join(mirror.root, file.path))).toString(),
        "firststable encoded music data",
      );
    },
  );
}

test("incomplete or inconsistent snapshots leave the previous export playable", async (t) => {
  const { run, state, client } = await syncFixture(t);
  assert.equal((await run()).error, null);
  const { catalog, sync } = client().account;
  const accepted = catalog.snapshot;
  const path = join(
    sync.mirror.root,
    sync.mirror.item("audio:" + track.id).path,
  );
  const original = await readFile(path);
  state.catalogRevision = "c2";
  for (const invalid of [
    { genres: undefined },
    { tracks: [{ ...track, mediaVersion: "a".repeat(64) }] },
  ]) {
    state.snapshotOverride = invalid;
    assert.ok((await run()).error);
    assert.deepEqual(state.routes, ["/api/sync/status", "/api/sync/snapshot"]);
    assert.equal(catalog.snapshot, accepted);
    assert.deepEqual(await readFile(path), original);
  }
  state.snapshotOverride = undefined;
  assert.equal((await run()).error, null);
  assert.equal(state.audioRequests.length, 1);
});

test("invalid detail references keep the accepted library and its lyrics", async (t) => {
  const { run, state, client } = await syncFixture(t);
  assert.equal((await run()).error, null);
  const catalog = client().account.catalog;
  const accepted = catalog.snapshot;
  state.catalogRevision = "new";
  for (const invalid of [
    { [user.id]: { plain: "wrong" } },
    { [track.id]: { trackId: user.id } },
    { bad: {} },
  ]) {
    state.details = invalid;
    assert.ok((await run()).error);
    assert.equal(catalog.snapshot, accepted);
    assert.equal(
      catalog.detail(accepted.detailsRevision, "lyrics", track.id).plain,
      "hello",
    );
  }
});
