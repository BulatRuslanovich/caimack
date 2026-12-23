// SPDX-License-Identifier: AGPL-3.0-only
// Run from the repository root with Node 24. See scripts/offline/README.md.
import assert from "node:assert/strict";
import { readFile, mkdir, mkdtemp, realpath, rm } from "node:fs/promises";
import { join, resolve } from "node:path";
import { tmpdir } from "node:os";
import { pathToFileURL } from "node:url";
import { createHash } from "node:crypto";

const app = resolve(process.env.DESKTOP_APP || "desktop/app");
const load = async (file) => import(pathToFileURL(join(app, file + ".mjs")));
const { Storage } = await load("storage");
const { Catalog } = await load("catalog");
const { ServerSession } = await load("server");
const { Assets } = await load("downloads");
const { LibrarySync } = await load("sync");
const url = new URL(process.env.FIXTURE_URL || "http://127.0.0.1:28480");
assert.ok(["localhost", "127.0.0.1"].includes(url.hostname));
const remote = url.protocol === "https:";
const mode = process.env.FIXTURE_MODE || "plain";
async function select(stage) {
  const info = await fetch(
    new URL("/api/fixture?stage=" + stage + "&mode=" + mode, url),
  );
  assert.equal(info.status, 200);
  return info.json();
}
const { user, count } = await select("first");
const root = await mkdtemp(join(tmpdir(), "caimack-offline-"));
await mkdir(join(root, "music"));
const folder = await realpath(join(root, "music"));
const db = new Storage(join(root, "db"));
const scope = "benchmark";
db.set("user", user);
const session = new ServerSession(
  { server: url.origin },
  { get: async () => [] },
  db,
);
const request = session.request.bind(session);
let traffic;
session.request = async (path, options) => {
  const response = await request(path, options);
  const route = path.split("?")[0].split("/").at(-1);
  const item = (traffic[route] ??= { calls: 0, bytes: 0 });
  item.calls++;
  if (response.status === 206) item.partial = (item.partial || 0) + 1;
  if (response.headers.get("content-encoding"))
    item.encoding = response.headers.get("content-encoding");
  return new Response(
    response.body.pipeThrough(
      new TransformStream({
        transform(chunk, controller) {
          item.bytes += chunk.length;
          controller.enqueue(chunk);
        },
      }),
    ),
    { status: response.status, headers: response.headers },
  );
};
const makeSync = () =>
  new LibrarySync(
    db,
    scope,
    root,
    session,
    user,
    new Catalog(db, scope, user),
    new Assets(db, scope, root, session),
    readFile,
  );
let sync = makeSync();
const modern = "automatic" in sync;
const passes = Number(process.env.IDLE_PASSES || 96);
const digest = async (path) =>
  createHash("sha256")
    .update(await readFile(path))
    .digest("hex");
try {
  sync.configure({ folder });
  sync.configure({
    enabled: true,
    ...(modern ? { remote, manual: remote } : {}),
  });
  if (remote && modern) {
    sync.schedule(0);
    assert.equal(sync.actionTimer, null);
    assert.equal(sync.automatic(), false);
    sync.start(false, true);
    assert.equal(sync.work, null);
    sync.configure({ manual: false });
  }
  for (const stage of ["first", "idle", "like", "add", "break", "resume"]) {
    await select(stage);
    if (stage === "resume") {
      await sync.close();
      sync = makeSync();
    }
    traffic = {};
    const iterations = stage === "idle" ? passes : 1;
    const start = performance.now();
    let confirmation = null;
    for (let i = 0; i < iterations; i++) {
      sync.start(false, stage === "idle");
      const timer = setInterval(() => {
        if (sync.answer) {
          confirmation = sync.status().confirmation;
          sync.answer(true);
        }
      }, 10);
      try {
        await sync.work;
      } finally {
        clearInterval(timer);
      }
      if (stage !== "break") assert.equal(sync.status().error, null);
    }
    const ms = Math.round(performance.now() - start);
    const counters = await fetch(new URL("/api/fixture", url)).then((r) =>
      r.json(),
    );
    assert.equal(counters.stage, stage);
    assert.equal(counters.snapshotBuilds, traffic.snapshot?.calls ?? 0);
    assert.equal(counters.repeatedAudio, 0);
    const metrics = Object.values(traffic);
    const requests = metrics.reduce((n, x) => n + x.calls, 0),
      bytes = metrics.reduce((n, x) => n + x.bytes, 0);
    console.log(
      JSON.stringify({
        os: process.platform,
        modern,
        remote,
        mode,
        count,
        stage,
        iterations,
        ms,
        requests,
        bytes,
        traffic,
        snapshotBuilds: counters.snapshotBuilds,
        repeatedAudio: counters.repeatedAudio,
        confirmation,
        error: sync.status().error,
      }),
    );
    if (stage === "first") {
      assert.equal(traffic.snapshot.calls, 1);
      assert.equal(traffic.audio.calls, count);
      if (remote && modern) assert.equal(confirmation.count, count);
    }
    if (stage === "idle" && modern) {
      assert.equal(requests, iterations);
      assert.equal(traffic.status.calls, iterations);
      assert.ok(bytes <= iterations * 1024);
    }
    if (stage === "like") {
      assert.equal(sync.catalog.snapshot.tracks[0].isFavorite, true);
      if (modern) {
        assert.equal(requests, 2);
        assert.equal(traffic.state.calls, 1);
      }
    }
    if (stage === "add") assert.equal(traffic.audio.calls, 1);
    if (stage === "break") assert.ok(sync.status().error);
    if (stage === "resume") {
      if (modern) assert.equal(traffic.snapshot, undefined);
      assert.equal(traffic.audio.partial, 1);
    }
    if (stage !== "break") {
      for (const file of [
        sync.catalog.snapshot.files[0],
        sync.catalog.snapshot.files.at(-1),
      ]) {
        const record = sync.mirror.item("audio:" + file.id);
        assert.equal(
          await digest(join(sync.mirror.root, record.path)),
          file.fileHash,
        );
      }
    }
  }
} finally {
  await sync.close();
  db.db.close();
  await rm(root, { recursive: true, force: true });
}
