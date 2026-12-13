// SPDX-License-Identifier: AGPL-3.0-only

// Browser integration checks for the real React player. The deterministic API
// fixture complements the Rust tests of the production HTTP/SSE protocol.
import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { createServer } from "node:http";
import { mkdtemp, readFile, writeFile } from "node:fs/promises";
import { existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";

const root = resolve(import.meta.dirname, "..");
const { version: appVersion } = JSON.parse(await readFile(join(root, "package.json"), "utf8"));
const artifacts = await mkdtemp(join(tmpdir(), "caimack-connect-"));
const browserPath =
  process.env.CAIMACK_TEST_BROWSER ||
  [
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
    "C:/Program Files/Google/Chrome/Application/chrome.exe",
    "/usr/bin/chromium",
    "/usr/bin/google-chrome",
  ].find(existsSync);
assert(browserPath, "Set CAIMACK_TEST_BROWSER to a Chromium browser executable");
let disableAutoTransfer = false;
let largePlaylist = false;
const user = { id: randomUUID(), username: "connect-test", isAdmin: false };
const albumId = randomUUID();
const artistId = randomUUID();
const playlistId = randomUUID();
const tracks = ["First tone", "Second tone", "Third tone"].map((title) => ({
  id: randomUUID(),
  title,
  artistId,
  artistName: "Connect test",
  albumId,
  albumTitle: "Test album",
  durationSeconds: 240,
  originalFileName: "silence.wav",
  isFavorite: false,
  hasCover: false,
  hasLyrics: false,
  createdAt: new Date().toISOString(),
  codec: "wav",
}));
const album = {
  id: albumId,
  title: "Test album",
  artistId,
  artistName: "Connect test",
  trackCount: 3,
  durationSeconds: 720,
  hasCover: false,
  createdAt: new Date().toISOString(),
};
const playlist = {
  id: playlistId,
  name: "Test playlist",
  isPublic: false,
  ownerId: user.id,
  ownerName: user.username,
  trackCount: 3,
  durationSeconds: 720,
  hasCover: false,
  coverTrackId: tracks[0].id,
  createdAt: new Date().toISOString(),
  updatedAt: new Date().toISOString(),
};
const lyrics = {
  plain: "",
  lines: Array.from({ length: 20 }, (_, index) => ({
    at: index * 5000,
    text: `Lyric line ${index + 1}`,
  })),
};
const audio = Buffer.alloc(44 + 8000 * 2 * 240);
audio.write("RIFF");
audio.writeUInt32LE(audio.length - 8, 4);
audio.write("WAVEfmt ", 8);
audio.writeUInt32LE(16, 16);
audio.writeUInt16LE(1, 20);
audio.writeUInt16LE(1, 22);
audio.writeUInt32LE(8000, 24);
audio.writeUInt32LE(16000, 28);
audio.writeUInt16LE(2, 32);
audio.writeUInt16LE(16, 34);
audio.write("data", 36);
audio.writeUInt32LE(audio.length - 44, 40);
let version = 0;
const epoch = randomUUID();
let playback = null;
let holder = null;
let audiobooksEnabled = false;
const playbackSignals = [];
const devices = new Map();
const pending = new Map();
const commands = [];
const errors = [];
const requests = new Map();
const snapshot = () => ({
  epoch,
  version,
  devices: [...devices.values()].map((device) => ({
    id: device.id,
    name: device.name,
    connectionId: device.connectionId,
    kind: "web",
  })),
  playback,
});
const event = (response, kind, data) => {
  if (!response.writableEnded && !response.destroyed)
    response.write(`event: ${kind}\ndata: ${JSON.stringify(data)}\n\n`);
};
const broadcast = () => {
  version++;
  for (const device of devices.values()) event(device.response, "snapshot", snapshot());
};
const json = (response, body, status = 200) => {
  response.writeHead(status, { "Content-Type": "application/json" });
  response.end(JSON.stringify(body));
};
const problem = (response) =>
  json(response, { detail: "Playback fixture rejected a stale request" }, 409);

const backend = createServer(async (request, response) => {
  try {
    const url = new URL(request.url, "http://localhost");
    const path = url.pathname;
    requests.set(`${request.method} ${path}`, (requests.get(`${request.method} ${path}`) || 0) + 1);
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const raw = Buffer.concat(chunks).toString();
    const body = raw ? JSON.parse(raw) : {};
    if (path === "/api/playback/connect/events") {
      response.writeHead(200, {
        "Content-Type": "text/event-stream",
        "Cache-Control": "no-cache, no-transform",
        "X-Accel-Buffering": "no",
      });
      response.flushHeaders();
      const id = url.searchParams.get("deviceId");
      const device = {
        id,
        name: `Test output ${devices.size + 1}`,
        connectionId: randomUUID(),
        audiobookExperiment: url.searchParams.get("audiobookExperiment") === "true",
        response,
      };
      devices.set(id, device);
      broadcast();
      if (device.audiobookExperiment) event(response, "audiobook-experiment", audiobooksEnabled);
      response.on("close", () => {
        if (devices.get(id) === device) {
          devices.delete(id);
          if (devices.size < 2) playback = null;
          broadcast();
        }
      });
      return;
    }
    if (path === "/api/experiments/audiobooks")
      return json(response, { enabled: audiobooksEnabled });
    if (path === "/api/admin/experiments/audiobooks") {
      audiobooksEnabled = body.enabled;
      for (const device of devices.values()) {
        if (device.audiobookExperiment)
          event(device.response, "audiobook-experiment", audiobooksEnabled);
      }
      return json(response, { enabled: audiobooksEnabled });
    }
    if (path === "/api/audiobooks") return json(response, [], audiobooksEnabled ? 200 : 403);
    if (path === "/api/playback/session") {
      response.writeHead(200, {
        "Content-Type": "text/event-stream",
        "Cache-Control": "no-cache, no-transform",
        "X-Accel-Buffering": "no",
      });
      response.flushHeaders();
      const id = url.searchParams.get("deviceId");
      if (holder && holder.id !== id)
        event(holder.response, "displaced", { deviceId: id, deviceName: "Test output" });
      const claim = { id, response };
      holder = claim;
      event(response, "claimed", id);
      response.on("close", () => {
        if (holder === claim) holder = null;
      });
      return;
    }
    if (path === "/api/playback/connect/heartbeat") {
      response.writeHead(204);
      response.end();
      return;
    }
    if (path === "/api/playback/connect/state") {
      if (
        devices.get(body.deviceId)?.connectionId !== body.connectionId ||
        (holder && holder.id !== body.deviceId)
      )
        return problem(response);
      const changed =
        playback?.deviceId !== body.deviceId ||
        JSON.stringify(playback.trackIds) !== JSON.stringify(body.state.trackIds) ||
        JSON.stringify(playback.order) !== JSON.stringify(body.state.order);
      playback = {
        ...body.state,
        deviceId: body.deviceId,
        queueRevision: (playback?.queueRevision ?? 0) + Number(changed),
        reportedAt: new Date().toISOString(),
      };
      broadcast();
      return json(response, snapshot());
    }
    if (path === "/api/playback/connect/commands") {
      const target = devices.get(body.deviceId);
      if (!target || (body.queueRevision != null && body.queueRevision !== playback?.queueRevision))
        return problem(response);
      commands.push(body.command);
      pending.set(body.id, response);
      event(target.response, "command", {
        id: body.id,
        connectionId: target.connectionId,
        expiresAt: new Date(Date.now() + 10000).toISOString(),
        queueRevision: body.queueRevision ?? null,
        command: body.command,
      });
      return;
    }
    if (path.endsWith("/ack")) {
      const id = path.split("/").at(-2);
      const waiting = pending.get(id);
      pending.delete(id);
      if (waiting) {
        if (body.error) problem(waiting);
        else json(waiting, snapshot());
      }
      response.writeHead(204);
      response.end();
      return;
    }
    if (path === "/api/auth/me" || path === "/api/auth/login") return json(response, user);
    if (path === "/api/config")
      return json(response, {
        version: appVersion,
        maxUploadBytes: 10000000,
        maxImageUploadBytes: 1000000,
        accessTokenMinutes: 60,
        recommendationsEnabled: false,
      });
    if (path === "/api/me/settings")
      return json(response, { quality: "Original", timeZone: "UTC", disableAutoTransfer });
    if (path === "/api/home/feed") return json(response, { blocks: [] });
    if (path === "/api/library/overview")
      return json(response, {
        stats: {
          trackCount: 3,
          albumCount: 0,
          favoriteCount: 0,
          totalDurationSeconds: 720,
          totalBytes: 0,
          freeBytes: 0,
        },
        recentTracks: tracks,
        recentAlbums: [],
        recentArtists: [],
        topGenres: [],
      });
    if (path === "/api/tracks")
      return json(response, { items: tracks, total: 3, page: 1, pageSize: 50, totalPages: 1 });
    if (path === `/api/albums/${albumId}`) return json(response, { ...album, tracks });
    if (path === "/api/albums")
      return json(response, { items: [album], total: 1, page: 1, pageSize: 50, totalPages: 1 });
    if (path === `/api/playlists/${playlistId}` && largePlaylist) {
      const items = Array.from({ length: 100_000 }, (_, i) => ({
        ...tracks[0],
        id: randomUUID(),
        title: `Large queue ${i + 1}`,
      }));
      return json(response, { ...playlist, trackCount: items.length, tracks: items });
    }
    if (path === `/api/playlists/${playlistId}`) return json(response, { ...playlist, tracks });
    if (path === "/api/playlists") return json(response, [playlist]);
    if (path === "/api/tracks/lookup")
      return json(
        response,
        tracks.filter((track) => body.ids.includes(track.id)),
      );
    if (path.endsWith("/waveform")) return json(response, { peaks: [] });
    if (path.endsWith("/lyrics"))
      return json(response, { ...lyrics, trackId: path.split("/").at(-2), source: "Manual" });
    if (path.endsWith("/hls/master.m3u8"))
      return json(response, { detail: "No adaptive rendition in this fixture" }, 404);
    if (path.endsWith("/stream")) {
      const range = /bytes=(\d+)-(\d*)/.exec(request.headers.range || "");
      const from = range ? Number(range[1]) : 0;
      const to = range?.[2] ? Number(range[2]) : audio.length - 1;
      response.writeHead(range ? 206 : 200, {
        "Content-Type": "audio/wav",
        "Accept-Ranges": "bytes",
        "Content-Length": to - from + 1,
        ...(range ? { "Content-Range": `bytes ${from}-${to}/${audio.length}` } : {}),
      });
      response.end(audio.subarray(from, to + 1));
      return;
    }
    if (path === "/api/history" || path === "/api/playback/signals") {
      if (path === "/api/playback/signals") playbackSignals.push(...body.events);
      response.writeHead(204);
      response.end();
      return;
    }
    return json(response, []);
  } catch (error) {
    errors.push(String(error));
    if (!response.headersSent) json(response, {}, 500);
    else response.end();
  }
});
await new Promise((resolve) => backend.listen(0, "127.0.0.1", resolve));
const backendUrl = `http://127.0.0.1:${backend.address().port}`;
const frontendPort = Number(process.env.CAIMACK_TEST_PORT || 3197);
const frontendUrl = `http://127.0.0.1:${frontendPort}`;
let serverLog = "";
const next = spawn(
  process.execPath,
  [
    "node_modules/next/dist/bin/next",
    "dev",
    "--webpack",
    "--hostname",
    "127.0.0.1",
    "--port",
    String(frontendPort),
  ],
  {
    cwd: root,
    env: { ...process.env, BACKEND_INTERNAL_URL: backendUrl },
    windowsHide: true,
    stdio: ["ignore", "pipe", "pipe"],
  },
);
for (const pipe of [next.stdout, next.stderr])
  pipe.on("data", (data) => {
    serverLog = (serverLog + data).slice(-30000);
  });
let browserLog = "";
const browser = spawn(
  browserPath,
  [
    "--headless=new",
    "--no-first-run",
    "--no-default-browser-check",
    "--disable-extensions",
    "--disable-features=HardwareMediaKeyHandling",
    "--password-store=basic",
    "--mute-audio",
    "--disable-background-media-suspend",
    "--disable-backgrounding-occluded-windows",
    "--disable-renderer-backgrounding",
    "--disable-background-timer-throttling",
    "--autoplay-policy=no-user-gesture-required",
    "--remote-debugging-port=0",
    `--user-data-dir=${join(artifacts, "browser")}`,
    "about:blank",
  ],
  { windowsHide: true, stdio: ["ignore", "ignore", "pipe"] },
);
browser.stderr.on("data", (data) => {
  browserLog = (browserLog + data).slice(-15000);
});

class Cdp {
  constructor(socket) {
    this.socket = socket;
    this.id = 0;
    this.pending = new Map();
    socket.addEventListener("message", (event) => {
      const data = JSON.parse(event.data);
      if (data.id) {
        const promise = this.pending.get(data.id);
        this.pending.delete(data.id);
        if (data.error) promise?.reject(new Error(JSON.stringify(data.error)));
        else promise?.resolve(data.result);
      }
      if (data.method === "Runtime.exceptionThrown")
        errors.push(
          data.params.exceptionDetails.exception?.description || data.params.exceptionDetails.text,
        );
    });
  }
  static async open(url) {
    const socket = new WebSocket(url);
    await new Promise((resolve, reject) => {
      socket.addEventListener("open", resolve);
      socket.addEventListener("error", reject);
    });
    return new Cdp(socket);
  }
  send(method, params = {}) {
    const id = ++this.id;
    return new Promise((resolve, reject) => {
      const timeout = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP timed out: ${method}`));
      }, 20000);
      this.pending.set(id, {
        resolve: (value) => {
          clearTimeout(timeout);
          resolve(value);
        },
        reject: (error) => {
          clearTimeout(timeout);
          reject(error);
        },
      });
      this.socket.send(JSON.stringify({ id, method, params }));
    });
  }
  async eval(expression) {
    const result = await this.send("Runtime.evaluate", {
      expression,
      returnByValue: true,
      awaitPromise: true,
    });
    if (result.exceptionDetails)
      throw new Error(
        result.exceptionDetails.exception?.description || result.exceptionDetails.text,
      );
    return result.result.value;
  }
  close() {
    this.socket.close();
  }
}
const sessions = [];
const until = async (check, description, ms = 60000) => {
  const end = Date.now() + ms;
  while (Date.now() < end) {
    if (await check()) return;
    await delay(200);
  }
  throw new Error(`Timed out: ${description}`);
};
const click = (page, label) =>
  until(
    () =>
      page.eval(
        `(() => { const b = [...document.querySelectorAll('button')].find(b => b.getAttribute('aria-label') === ${JSON.stringify(label)}); if (!b || b.disabled) return false; b.click(); return true; })()`,
      ),
    `button ${label}`,
    10000,
  );
const text = (page) => page.eval("document.querySelector('footer.player-shell')?.innerText || ''");
const playing = (page) =>
  page.eval(
    "[...document.querySelectorAll('audio')].some(audio => !audio.paused && audio.currentTime > 0)",
  );

try {
  await until(async () => {
    if (next.exitCode !== null) throw new Error(`Next.js exited during startup (${next.exitCode})`);
    try {
      const response = await fetch(`${frontendUrl}/login`);
      await response.body?.cancel();
      return response.ok;
    } catch {
      return false;
    }
  }, "Next.js startup");
  let debugging;
  await until(async () => {
    try {
      debugging = (await readFile(join(artifacts, "browser", "DevToolsActivePort"), "utf8")).split(
        "\n",
      )[0];
      return Boolean(debugging);
    } catch {
      return false;
    }
  }, "headless browser startup");
  const browserInfo = await (await fetch(`http://127.0.0.1:${debugging}/json/version`)).json();
  const browserSession = await Cdp.open(browserInfo.webSocketDebuggerUrl);
  sessions.push(browserSession);
  const page = async (savedPlayer, context) => {
    const { browserContextId } =
      context ?? (await browserSession.send("Target.createBrowserContext"));
    const { targetId } = await browserSession.send("Target.createTarget", {
      url: "about:blank",
      browserContextId,
      background: true,
    });
    const page = await Cdp.open(`ws://127.0.0.1:${debugging}/devtools/page/${targetId}`);
    sessions.push(page);
    await page.send("Runtime.enable");
    await page.send("Page.enable");
    await page.send("Page.addScriptToEvaluateOnNewDocument", {
      // Effects are off by default. Enable one explicitly for the fullscreen
      // renderer checks instead of depending on a previous browser preference.
      source: `if (location.origin === "${frontendUrl}") localStorage.setItem("music-streaming.player-effects", JSON.stringify({ effect: "aurora", intensity: 65, sensitivity: 65 }));`,
    });
    await page.send("Emulation.setDeviceMetricsOverride", {
      width: 1440,
      height: 1000,
      deviceScaleFactor: 1,
      mobile: false,
    });
    await page.send("Network.setCookie", {
      name: "ms_session",
      value: Buffer.from(JSON.stringify(user)).toString("base64url"),
      url: frontendUrl,
    });
    for (const [name, value] of [
      ["ms_refresh", "fixture-refresh"],
      ["ms_access", "fixture-access"],
      ["ms_locale", "en"],
    ])
      await page.send("Network.setCookie", { name, value, url: frontendUrl });
    const seed =
      savedPlayer &&
      (await page.send("Page.addScriptToEvaluateOnNewDocument", {
        source: `localStorage.setItem("music-streaming.player:${user.id}", JSON.stringify(${JSON.stringify(savedPlayer)}));`,
      }));
    await page.send("Page.navigate", { url: `${frontendUrl}/search?tab=tracks` });
    await until(
      // The controller may already have received the renderer's playing state.
      () =>
        page.eval(
          `!!document.querySelector('[aria-label="Play First tone"], [aria-label="Pause First tone"]')`,
        ),
      "track list hydration",
    );
    if (seed)
      await page.send("Page.removeScriptToEvaluateOnNewDocument", { identifier: seed.identifier });
    return { page, targetId, browserContextId };
  };
  const cursor = (tab) =>
    tab.eval(`new Promise((resolve, reject) => {
    const request = indexedDB.open('caimack-player');
    request.onerror = () => reject(request.error);
    request.onsuccess = () => {
      const db = request.result;
      const read = db.transaction('sessions').objectStore('sessions').get('${user.id}');
      read.onsuccess = () => resolve(read.result);
      read.onerror = () => reject(read.error);
      db.close();
    };
  })`);
  {
    const queue = [...tracks, { ...tracks[0], id: randomUUID(), title: "Fourth tone" }];
    const checks = () => requests.get("GET /api/auth/me") ?? 0;
    const before = checks();
    const profile = await page({ queue, index: 0, autoplay: false });
    const tab = profile.page;
    await tab.send("Page.bringToFront");
    const shuffle = 'footer.player-shell button[aria-label="Shuffle"]';
    await until(() => tab.eval(`!!document.querySelector('${shuffle}')`), "restored queue ready");
    // Fix the permutation to A,D,B,C for this click only.
    await tab.eval(`(() => {
      const random = Math.random;
      try {
        Math.random = () => 0.6;
        document.querySelector('${shuffle}').click();
      } finally { Math.random = random; }
    })()`);
    await until(async () => (await cursor(tab))?.shuffle, "shuffled queue saved");
    assert.equal(checks() - before, 1, "one session check on cold hydration");
    const timeOrigin = await tab.eval("performance.timeOrigin");
    await tab.send("Page.reload");
    await until(
      () =>
        tab.eval(
          `performance.timeOrigin !== ${timeOrigin} && document.querySelector('${shuffle}')?.getAttribute("aria-pressed") === "true"`,
        ),
      "shuffle restored after reload",
    );
    assert.equal(checks() - before, 2, "one more check on reload");
    await click(tab, "Playback queue");
    const titles = () =>
      tab.eval(
        `[...document.querySelectorAll('[data-queue-panel] .queue-row .font-semibold')].map(row => row.textContent)`,
      );
    await until(async () => (await titles()).length === 4, "restored queue visible");
    assert.deepEqual(
      await titles(),
      [0, 3, 1, 2].map((i) => queue[i].title),
    );
    await tab.eval(`document.querySelector('${shuffle}').click()`);
    await until(async () => (await cursor(tab))?.shuffle === false, "shuffle disabled");
    assert.deepEqual(
      await titles(),
      queue.map((track) => track.title),
      "original order after reload",
    );
    await browserSession.send("Target.disposeBrowserContext", {
      browserContextId: profile.browserContextId,
    });
    sessions.splice(sessions.indexOf(tab), 1);
    await until(() => devices.size === 0, "shuffle profile disconnected");
    console.log("Shuffle order after reload passed");
  }
  if (process.env.CAIMACK_TEST_LARGE_QUEUE) {
    largePlaylist = true;
    const profile = await page();
    const tab = profile.page;
    await tab.send("Page.bringToFront");
    await tab.eval(`(() => {
      window.chunkWrites = 0;
      const put = IDBObjectStore.prototype.put;
      IDBObjectStore.prototype.put = function(...args) {
        if (this.name === "chunks") window.chunkWrites++;
        return put.apply(this, args);
      };
      [...document.querySelectorAll('[aria-label="Result types"] button')]
        .find(b => b.textContent.trim() === 'Playlists').click();
    })()`);
    await click(tab, "Play Test playlist");
    await until(() => playing(tab), "large playlist playing");
    await until(async () => (await cursor(tab))?.length === 100_000, "large queue committed");
    const writes = await tab.eval("window.chunkWrites");
    assert.ok(writes > 1);
    await delay(31_000);
    assert.equal(await tab.eval("window.chunkWrites"), writes, "no periodic queue writes");
    await click(tab, "Pause");
    await until(async () => !(await playing(tab)), "large queue paused");
    await tab.send("Page.navigate", { url: "about:blank" });
    await until(() => devices.size === 0, "large queue closed");
    largePlaylist = false;
    const reloaded = await page(undefined, profile);
    await until(
      async () => (await text(reloaded.page)).includes("Large queue 1"),
      "large queue restored",
    );
    await browserSession.send("Target.disposeBrowserContext", {
      browserContextId: profile.browserContextId,
    });
    for (const entry of [profile, reloaded]) sessions.splice(sessions.indexOf(entry.page), 1);
    await until(() => devices.size === 0, "large queue disconnected");
    console.log("100,000 tracks restored without periodic queue writes");
  }
  {
    const first = await page();
    const second = await page(undefined, first);
    const leave = async (tab) => {
      await tab.send("Page.navigate", { url: "about:blank" });
      await until(() => tab.eval("location.href === 'about:blank'"), "tab left the player");
    };
    await until(() => devices.size === 2, "two tabs sharing storage");
    await first.page.send("Page.bringToFront");
    await click(first.page, "Play First tone");
    await until(() => playing(first.page), "first tab playing");
    await click(first.page, "Pause");
    await until(async () => !(await playing(first.page)), "first tab paused");
    await until(async () => (await cursor(second.page))?.length === 3, "queue visible across tabs");
    await leave(second.page);
    assert.equal((await cursor(first.page)).length, 3, "idle tab preserves the queue");
    await leave(first.page);
    await until(() => devices.size === 0, "both tabs disconnected");
    const restored = await page(undefined, first);
    await until(
      () =>
        restored.page.eval(
          "document.querySelector('footer.player-shell')?.innerText.includes('First tone')",
        ),
      "paused queue restored",
    );
    await click(restored.page, "Playback queue");
    await until(
      () =>
        restored.page.eval(`(() => {
      const clear = [...document.querySelectorAll('[data-queue-panel] button')].find(b => b.textContent.trim() === 'Clear');
      clear?.click();
      return !!clear;
    })()`),
      "explicitly clear restored queue",
    );
    await until(async () => (await cursor(restored.page)).length === 0, "clear persisted");
    // Leave the owner first. Returning through history may resume a cached, stale player.
    await leave(restored.page);
    const history = await first.page.send("Page.getNavigationHistory");
    await first.page.send("Page.navigateToHistoryEntry", {
      entryId: history.entries[history.currentIndex - 1].id,
    });
    await until(
      () => first.page.eval(`!!document.querySelector('[aria-label="Play First tone"]')`),
      "first tab returned through history",
    );
    await leave(first.page);
    const reopened = await page(undefined, first);
    assert.equal((await cursor(reopened.page)).length, 0, "clear survives both tabs");
    await browserSession.send("Target.disposeBrowserContext", {
      browserContextId: first.browserContextId,
    });
    for (const tab of [first, second, restored, reopened])
      sessions.splice(sessions.indexOf(tab.page), 1);
    await until(() => devices.size === 0, "shared profile disconnected");
    console.log("Shared profile queue persistence passed");
  }
  const stateRequests = () => requests.get("PUT /api/playback/connect/state") ?? 0;
  const initialReports = stateRequests();
  {
    const { page: player, targetId } = await page({
      queue: tracks.slice(0, 2),
      index: 0,
      repeat: "one",
      autoplay: false,
      crossfade: 8,
    });
    await player.send("Page.bringToFront");
    await click(player, "Open the full player");
    const active = "[...document.querySelectorAll('audio')].filter(a => !a.paused)";
    const play = async () => {
      await player.eval(`document.querySelector('[role=dialog] button[aria-label=Play]').click()`);
      await until(() => playing(player), "full player resumes");
    };
    const arm = async () => {
      await player.eval(`document.querySelector('[role=dialog] button[aria-label="Sleep timer"]')
        .dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, button: 0, pointerType: 'mouse' }))`);
      await until(
        () =>
          player.eval(`(() => {
        const item = [...document.querySelectorAll('[role=menuitem]')].find(i => i.textContent.trim() === 'End of track');
        item?.click();
        return !!item;
      })()`),
        "end of track menu item",
        5000,
      );
      await until(
        () =>
          player.eval(
            `!!document.querySelector('[aria-label="Sleep timer: stops after this track"]')`,
          ),
        "timer armed",
        5000,
      );
    };
    const end = (index) =>
      player.eval(
        `${active}.find(a => a.dataset.trackId === "${tracks[index].id}").currentTime = 239.6`,
      );
    const stopped = (repeat, index) =>
      until(
        async () => {
          const saved = await cursor(player);
          return (
            saved?.repeat === repeat &&
            saved.index === index &&
            player.eval(`
      ${active}.length === 0 && !!document.querySelector('[role=dialog] button[aria-label=Play]') &&
      !!document.querySelector('[role=dialog] button[aria-label="Sleep timer"]')`)
          );
        },
        `stopped with repeat ${repeat}`,
        5000,
      );
    const started = (index) =>
      until(
        () =>
          player.eval(`${active}.some(a =>
      a.dataset.trackId === "${tracks[index].id}" && a.currentTime > 0.1 && a.currentTime < 2)`),
        `playing entry ${index}`,
        5000,
      );

    await until(
      () => player.eval(`!!document.querySelector('[role=dialog] button[aria-label=Play]')`),
      "full player ready",
    );
    await play();
    await arm();
    await end(0);
    await stopped("one", 0);
    await play();
    await end(0);
    await started(0);
    await click(player, "Repeat: one track");
    await player.eval(`${active}[0].currentTime = 231`);
    await until(() => player.eval(`${active}.length === 2`), "crossfade started", 6000);
    await arm();
    await end(1);
    await stopped("off", 1);
    await play();
    await end(1);
    await stopped("off", 1);
    await click(player, "Repeat: off");
    await play();
    await end(1);
    await started(0);
    await arm();
    await end(0);
    await stopped("all", 1);
    await browserSession.send("Target.closeTarget", { targetId });
    sessions.splice(sessions.indexOf(player), 1);
    await until(() => devices.size === 0, "sleep timer test disconnected");
    console.log("End-of-track timer and repeat modes passed");
  }
  for (const queue of [[tracks[0]], [tracks[0], tracks[0]]]) {
    const { page: player, targetId } = await page({
      queue,
      index: 0,
      repeat: "all",
      autoplay: false,
    });
    await player.send("Page.bringToFront");
    await until(
      () => player.eval("!!document.querySelector('footer.player-shell [aria-label=Play]')"),
      "restored player",
    );
    await player.eval("document.querySelector('footer.player-shell [aria-label=Play]').click()");
    await until(() => playing(player), "restored queue playing");
    const audio = "[...document.querySelectorAll('audio')].find(a => !a.paused)";
    const restarted = async (index, action) => {
      await until(
        async () =>
          (await cursor(player))?.index === index &&
          player.eval(`(() => {
        const a = ${audio};
        return a && !a.ended && a.currentTime > 0.1 && a.currentTime < 1.5 &&
          !!document.querySelector('footer.player-shell [aria-label=Pause]');
      })()`),
        action,
        5000,
      );
    };
    if (queue.length === 2) {
      await player.eval(`${audio}.currentTime = 5`);
      await player.eval(
        `document.querySelector('footer.player-shell [aria-label="Add to favourites"]').click()`,
      );
      await until(
        () =>
          player.eval(
            `!!document.querySelector('footer.player-shell [aria-label="Remove from favourites"]')`,
          ),
        "current track marked as favourite",
      );
      assert.ok(await player.eval(`${audio}.currentTime >= 5`), "metadata preserves playback");
      await click(player, "Next track");
      await restarted(1, "next restarts the duplicate");
      await player.eval(`${audio}.currentTime = 2`);
      await click(player, "Previous track");
      await restarted(0, "previous restarts the first copy");
    }
    const completed = () => playbackSignals.filter((e) => e.type === "trackCompleted").length;
    const before = completed();
    await player.eval(`${audio}.currentTime = 239.6`);
    await restarted(queue.length - 1, "natural end restarts the same source");
    await until(() => completed() > before, "completion reported once");
    assert.equal(completed(), before + 1);
    await browserSession.send("Target.closeTarget", { targetId });
    sessions.splice(sessions.indexOf(player), 1);
    await until(() => devices.size === 0, "repeat test disconnected");
  }
  console.log("Repeat all and duplicate queue entries passed");
  const renderer = await page();
  await until(() => devices.size === 1, "renderer online on its own");
  await renderer.page.send("Page.bringToFront");
  await click(renderer.page, "Play First tone");
  await until(() => playing(renderer.page), "first track playing");
  // The fixture uses tracks without cover images. The sleeve and the spinning
  // disc must travel together, without restarting the current media element.
  const opening = await renderer.page.eval(`(() => {
    const audio = [...document.querySelectorAll('audio')].find(audio => !audio.paused);
    const events = [];
    const capture = event => events.push(event.type);
    const types = ["pause", "seeking", "emptied", "waiting"];
    for (const type of types) audio.addEventListener(type, capture);
    const start = audio.currentTime;
    window.finishPlayerCheck = () => {
      for (const type of types) audio.removeEventListener(type, capture);
      delete window.finishPlayerCheck;
      return {events, advanced: !audio.paused && audio.currentTime > start};
    };
    const artwork = document.querySelector('.player-artwork');
    const name = getComputedStyle(artwork.querySelector('.record')).viewTransitionName;
    artwork.click();
    return name;
  })()`);
  await until(
    () =>
      renderer.page.eval(
        "!!document.querySelector('.fullscreen-player-art .record') && !document.documentElement.dataset.playerTransition",
      ),
    "fullscreen record finished opening",
  );
  assert.equal(opening, "player-record");
  assert.equal(
    await renderer.page.eval(
      "getComputedStyle(document.querySelector('.fullscreen-player-art .record')).viewTransitionName",
    ),
    opening,
  );
  await click(renderer.page, "Close the full player");
  await until(
    () =>
      renderer.page.eval(
        "!document.querySelector('[data-player-fullscreen]') && !document.documentElement.dataset.playerTransition",
      ),
    "fullscreen record returned to the player bar",
  );
  assert.deepEqual(await renderer.page.eval("window.finishPlayerCheck()"), {
    events: [],
    advanced: true,
  });

  const space = async (label) => {
    await renderer.page.eval(
      label
        ? `[...document.querySelectorAll('footer button[aria-label="${label}"]')].find(button => button.getClientRects().length).focus()`
        : "document.activeElement.blur()",
    );
    for (const type of ["keyDown", "keyUp"])
      await renderer.page.send("Input.dispatchKeyEvent", {
        type,
        code: "Space",
        key: " ",
        windowsVirtualKeyCode: 32,
        text: type === "keyDown" ? " " : "",
      });
  };
  await space("Mute");
  await until(
    () =>
      renderer.page.eval(`!!document.querySelector('footer button[aria-label="Unmute"]')
    && [...document.querySelectorAll("audio")].some(a => !a.paused && a.muted)`),
    "Space activates Mute",
    5000,
  );
  await space("Unmute");
  await space();
  await until(async () => !(await playing(renderer.page)), "background Space pauses");
  await space();
  await until(() => playing(renderer.page), "background Space resumes");
  for (const track of tracks.slice(1)) {
    await space("Next track");
    await until(
      () =>
        renderer.page.eval(`[...document.querySelectorAll('audio')].some(audio =>
        !audio.paused && audio.currentTime > 0 && audio.currentSrc.includes(${JSON.stringify(track.id)}))`),
      `${track.title} playing`,
    );
  }
  await click(renderer.page, "Next track");
  await until(async () => !(await playing(renderer.page)), "next pauses at the end of the queue");
  await click(renderer.page, "Play");
  await until(() => playing(renderer.page), "last track resumes");
  await renderer.page.eval(`(() => {
    const audio = [...document.querySelectorAll('audio')].find(audio => !audio.paused);
    audio.currentTime = audio.duration - 0.25;
  })()`);
  await until(
    () =>
      playbackSignals.some(
        (event) => event.trackId === tracks[2].id && event.type === "trackCompleted",
      ),
    "resuming the last track still records its completion",
  );
  assert.ok(
    !playbackSignals.some(
      (event) => event.trackId === tracks[2].id && event.type === "trackSkipped",
    ),
  );
  await click(renderer.page, "Play First tone");
  await until(() => playing(renderer.page), "renderer audio started");
  await delay(2200);
  assert.equal(stateRequests(), initialReports, "a lone renderer does not publish playback state");

  const controller = await page();
  await until(() => devices.size === 2, "both playback devices online");
  await renderer.page.send("Page.bringToFront");
  await until(
    () => playback?.trackIds[playback.index] === tracks[0].id && playback.positionSeconds > 0,
    "peer receives current track and position",
  );
  if (!(await playing(renderer.page))) await click(renderer.page, "Play First tone");
  await until(() => playing(renderer.page), "renderer is playing after the peer arrives");
  console.log("Renderer sends playback state only after the controller arrives");

  const setAudiobooks = async (enabled) => {
    const result = await fetch(`${backendUrl}/api/admin/experiments/audiobooks`, {
      method: "PUT",
      body: JSON.stringify({ enabled }),
    });
    assert.equal(result.ok, true);
    await until(async () => {
      const links = await Promise.all(
        [renderer.page, controller.page].map((page) =>
          page.eval(`Boolean(document.querySelector('a[href="/audiobooks?view=catalog"]'))`),
        ),
      );
      return links.every((visible) => visible === enabled);
    }, `audiobook navigation updates on both devices (${enabled})`);
  };
  assert.equal(requests.get("GET /api/audiobooks") ?? 0, 0);
  await setAudiobooks(true);
  await until(() => requests.get("GET /api/audiobooks") >= 2, "both devices load the catalog");
  const enabledCatalogRequests = requests.get("GET /api/audiobooks");
  await delay(21_000);
  assert.equal(requests.get("GET /api/audiobooks"), enabledCatalogRequests);
  await setAudiobooks(false);
  const catalogRequests = requests.get("GET /api/audiobooks");

  await click(renderer.page, "Pause");
  await until(() => playback?.isPlaying === false, "renderer reports the pause");
  const pausedRequests = requests.get("PUT /api/playback/connect/state");
  const experimentRequests = requests.get("GET /api/experiments/audiobooks");
  await delay(4_500);
  assert.equal(requests.get("PUT /api/playback/connect/state"), pausedRequests);
  assert.equal(requests.get("GET /api/experiments/audiobooks"), experimentRequests);
  assert.equal(requests.get("GET /api/audiobooks"), catalogRequests);
  await click(renderer.page, "Play");
  await until(() => playing(renderer.page), "renderer resumes after the pause");
  console.log("Audiobook updates and idle requests passed");
  const mediaRace = await renderer.page.eval(`(async () => {
    const audio = [...document.querySelectorAll('audio')].find(audio => !audio.paused);
    const events = [];
    const record = event => events.push(event.type);
    audio.addEventListener('play', record);
    audio.addEventListener('pause', record);
    const before = audio.currentTime;
    try {
      // Both events are queued, but paused is already false when pause arrives.
      audio.pause();
      await audio.play();
      await new Promise(resolve => setTimeout(resolve, 750));
      return { events, paused: audio.paused, advanced: audio.currentTime > before,
        displayedPlaying: navigator.mediaSession.playbackState === 'playing' };
    } finally {
      audio.removeEventListener('play', record);
      audio.removeEventListener('pause', record);
    }
  })()`);
  assert.deepEqual(mediaRace.events, ["pause", "play"], "media events must not feed back");
  assert.equal(mediaRace.paused, false, "quick pause/resume keeps audio playing");
  assert.equal(mediaRace.advanced, true, "playback position advances after the race");
  assert.equal(mediaRace.displayedPlaying, true, "player state matches actual audio");
  console.log("Queued pause/play regression passed");
  await renderer.page.eval(`(() => {
    const audio = [...document.querySelectorAll('audio')].find(audio => !audio.paused);
    audio.currentTime = audio.duration;
  })()`);
  await until(
    () =>
      renderer.page.eval(`[...document.querySelectorAll('audio')].some(audio =>
      audio.currentSrc.includes(${JSON.stringify(tracks[1].id)}) && !audio.paused && audio.currentTime > 0.2
    )`),
    "the next track plays after the active audio reaches its end",
  );
  assert.equal(await renderer.page.eval("navigator.mediaSession.playbackState"), "playing");
  await click(renderer.page, "Play First tone");
  await until(
    async () =>
      (await text(renderer.page)).includes("First tone") && (await playing(renderer.page)),
    "renderer restarted on the first track",
  );
  console.log("Automatic track advance passed");
  await until(
    async () => (await text(controller.page)).includes("First tone"),
    "controller mirrors the renderer",
  );
  assert.equal(await playing(controller.page), false, "controller must not play audio");
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 1120,
    height: 900,
    deviceScaleFactor: 1,
    mobile: false,
  });
  await click(controller.page, "Playback queue");
  const sidebarWidth = () =>
    controller.page.eval("document.querySelector('.app-sidebar').getBoundingClientRect().width");
  await until(
    async () => (await sidebarWidth()) < 90,
    "the navigation compacts when the queue opens",
  );
  await click(controller.page, "Pin queue to the right");
  await until(
    () => controller.page.eval("Boolean(document.querySelector('[data-queue-panel=docked]'))"),
    "the queue can dock in the narrower window",
  );
  await click(controller.page, "Unpin queue");
  await click(controller.page, "Close the queue");
  await until(
    async () => (await sidebarWidth()) > 150,
    "the navigation expands when the queue closes",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 1440,
    height: 1000,
    deviceScaleFactor: 1,
    mobile: false,
  });
  // Shuffle the entire existing queue, including the previous history, and
  // then follow exactly the sequence shown in the remote queue panel.
  for (const title of ["Second tone", "Third tone"]) {
    await click(controller.page, "Next track");
    await until(async () => (await text(renderer.page)).includes(title), `advance to ${title}`);
  }
  const activeTime = () =>
    renderer.page.eval(
      `[...document.querySelectorAll('audio')].find(audio => !audio.paused && audio.currentSrc.includes(${JSON.stringify(tracks[2].id)}))?.currentTime || 0`,
    );
  await until(async () => (await activeTime()) > 0.2, "last track audio started");
  const beforeShuffleTime = await activeTime();
  await controller.page.eval(
    `document.querySelector('footer.player-shell button[aria-label="Shuffle"]').click()`,
  );
  await until(
    () => playback?.shuffle && playback.index === 0 && playback.trackIds[0] === tracks[2].id,
    "whole queue shuffled from the last track",
  );
  const shuffledIds = [...playback.trackIds];
  assert.deepEqual([...shuffledIds].sort(), tracks.map((track) => track.id).sort());
  assert.deepEqual(playback.order, [0, 1, 2]);
  assert(
    (await activeTime()) >= beforeShuffleTime - 0.1,
    "shuffling preserves the playing track and its position",
  );
  await click(controller.page, "Playback queue");
  const shuffledTitles = shuffledIds.map((id) => tracks.find((track) => track.id === id).title);
  await until(
    async () =>
      JSON.stringify(
        await controller.page.eval(
          `[...document.querySelectorAll('[data-queue-panel] .queue-row .font-semibold')].map(row => row.textContent)`,
        ),
      ) === JSON.stringify(shuffledTitles),
    "visible queue matches the physical shuffled sequence",
  );
  const collectionQueue = [...playback.trackIds];
  const collectionIndex = playback.index;
  const collectionPlays = commands.filter((command) => command.type === "play").length;
  const navigate = async (href) => {
    await controller.page.eval(`(() => {
      const link = [...document.querySelectorAll('#content a')].find(link => link.getAttribute('href') === ${JSON.stringify(href)});
      if (!link) throw Error('Missing navigation link: ' + ${JSON.stringify(href)});
      link.click();
    })()`);
    await until(
      () => controller.page.eval(`location.pathname === ${JSON.stringify(href)}`),
      `navigate to ${href}`,
    );
  };
  const switchCatalogTab = async (tab) => {
    const label = tab[0].toUpperCase() + tab.slice(1);
    await controller.page.eval(`(() => {
      const button = [...document.querySelectorAll('[aria-label="Result types"] button')]
        .find(button => button.textContent.trim() === ${JSON.stringify(label)});
      if (!button) throw Error('Missing catalog tab: ' + ${JSON.stringify(label)});
      button.click();
    })()`);
    await until(
      () => controller.page.eval(`location.search === ${JSON.stringify(`?tab=${tab}`)}`),
      `open the ${tab} catalog tab`,
    );
  };
  const backToCatalog = async (tab) => {
    await controller.page.eval("history.back()");
    await until(
      () =>
        controller.page.eval(
          `location.pathname === "/search" && location.search === ${JSON.stringify(`?tab=${tab}`)}`,
        ),
      `return to the ${tab} catalog tab`,
    );
  };
  const toggleCollection = async (scope, name) => {
    const pause = `${scope} button[aria-label="Pause"]`;
    const play = `${scope} button[aria-label="Play ${name}"]`;
    await until(
      () => controller.page.eval(`Boolean(document.querySelector(${JSON.stringify(pause)}))`),
      `${name} pause icon`,
    );
    await controller.page.eval(`document.querySelector(${JSON.stringify(pause)}).click()`);
    await until(() => playback?.isPlaying === false, `${name} pauses the renderer`);
    await until(
      () => controller.page.eval(`Boolean(document.querySelector(${JSON.stringify(play)}))`),
      `${name} play icon`,
    );
    await controller.page.eval(`document.querySelector(${JSON.stringify(play)}).click()`);
    await until(() => playback?.isPlaying === true, `${name} resumes the renderer`);
    assert.deepEqual(
      playback.trackIds,
      collectionQueue,
      `${name} must preserve the shuffled queue`,
    );
    assert.equal(playback.index, collectionIndex, `${name} must preserve the selected track`);
    assert.equal(
      commands.filter((command) => command.type === "play").length,
      collectionPlays,
      `${name} must not restart playback`,
    );
  };
  await navigate(`/albums/${albumId}`);
  await toggleCollection("#content header", "Test album");
  await backToCatalog("tracks");
  await switchCatalogTab("playlists");
  await until(
    () =>
      controller.page.eval(
        `Boolean(document.querySelector('#content a[href="/playlists/${playlistId}"]'))`,
      ),
    "playlist card loaded",
  );
  await navigate(`/playlists/${playlistId}`);
  await toggleCollection(".playlist-toolbar", "Test playlist");
  await backToCatalog("playlists");
  await toggleCollection("#content .media-card", "Test playlist");
  await switchCatalogTab("albums");
  await toggleCollection("#content .media-card", "Test album");
  await switchCatalogTab("tracks");
  console.log("Collection header and card play/pause controls passed after shuffle");
  for (let index = 1; index < shuffledIds.length; index++) {
    await click(controller.page, "Next track");
    await until(
      () => playback?.index === index && playback.trackIds[index] === shuffledIds[index],
      `sequential shuffled queue entry ${index}`,
    );
    assert.deepEqual(playback.trackIds, shuffledIds, "next must not reshuffle the queue");
  }
  await controller.page.eval(
    `document.querySelector('footer.player-shell button[aria-label="Shuffle"]').click()`,
  );
  await until(() => playback?.shuffle === false, "shuffle disabled");
  await click(controller.page, "Playback queue");
  // The final shuffled entry can already be First tone, whose row button
  // toggles playback. Choose another song before starting the regular queue.
  await click(controller.page, "Play Third tone");
  await until(
    async () =>
      playback?.index === 0 &&
      playback.trackIds[0] === tracks[2].id &&
      (await text(controller.page)).includes("Third tone"),
    "another track selected before restoring the regular queue",
  );
  await click(controller.page, "Play First tone");
  await until(
    () => playback?.index === 0 && playback.trackIds[0] === tracks[0].id,
    "regular queue restored for transport checks",
  );
  await until(() => playing(renderer.page), "regular queue playback resumed");
  console.log("Whole queue shuffle and sequential visible playback passed");
  await click(controller.page, "Pause");
  await until(async () => !(await playing(renderer.page)), "remote pause applied");
  await click(controller.page, "Next track");
  await until(
    async () =>
      (await text(renderer.page)).includes("Second tone") &&
      (await text(controller.page)).includes("Second tone"),
    "remote next mirrored on both players",
  );
  await until(() => playing(renderer.page), "next track started on renderer");
  console.log("Remote transport controls passed");
  await controller.page.eval(
    `(() => { const input = document.querySelector('input[aria-label="Volume"]'); input.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowLeft', bubbles: true })); })()`,
  );
  await until(
    () => commands.some((command) => command.type === "setVolume") && playback?.volume === 0.95,
    "existing volume control changed the renderer volume",
  );
  await controller.page.eval(
    `document.querySelector('input[aria-label^="Seek"]').dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowRight', bubbles: true }))`,
  );
  await delay(100);
  await controller.page.eval(
    `document.querySelector('input[aria-label^="Seek"]').dispatchEvent(new KeyboardEvent('keyup', { key: 'ArrowRight', bubbles: true }))`,
  );
  await until(
    () => commands.some((command) => command.type === "seek"),
    "existing seek control sent a remote command",
  );
  await controller.page.eval(
    `document.querySelector('footer button[title^="Playing on"]').click()`,
  );
  await until(
    () => controller.page.eval("Boolean(document.querySelector('[role=dialog]'))"),
    "device selector opened",
  );
  await controller.page.eval(
    `Array.from(document.querySelectorAll('[role=dialog] button')).find(button => button.textContent.includes('This device')).click()`,
  );
  await controller.page.send("Page.bringToFront");
  await until(() => playing(controller.page), "playback transferred here");
  await until(
    async () => !(await playing(renderer.page)),
    "previous renderer stopped after transfer",
  );
  console.log("Transfer here passed");
  assert((await text(controller.page)).includes("Second tone"));
  await controller.page.eval(
    `document.querySelector('footer button[title="Playback devices"]').click()`,
  );
  await until(
    () => controller.page.eval("Boolean(document.querySelector('[role=dialog]'))"),
    "device selector reopened",
  );
  await controller.page.eval(
    `Array.from(document.querySelectorAll('[role=dialog] button')).find(button => button.textContent.includes('Test output')).click()`,
  );
  await renderer.page.send("Page.bringToFront");
  await until(() => playing(renderer.page), "playback transferred back to first device");
  await until(
    async () => !(await playing(controller.page)),
    "controller remained silent after transfer back",
  );
  await click(controller.page, "Playback queue");
  await controller.page.eval(`(() => {
    const edit = [...document.querySelectorAll('[data-queue-panel] button')].find(button =>
      button.textContent.trim() === 'Edit queue'
    );
    if (!edit) throw Error('Missing queue edit button');
    edit.click();
  })()`);
  await until(
    () =>
      controller.page.eval(
        "Boolean(document.querySelector('[aria-label=\"Remove Third tone from the queue\"]'))",
      ),
    "remote queue opened",
  );
  await click(controller.page, "Remove Third tone from the queue");
  await until(() => playback?.trackIds.length === 2, "queue deletion reached the renderer");
  await controller.page.eval(`(() => {
    const history = document.querySelector('[data-queue-panel] button[aria-expanded="false"]');
    history?.click();
  })()`);
  await until(
    () =>
      controller.page.eval(
        "Boolean(document.querySelector('[aria-label=\"Reorder First tone\"]'))",
      ),
    "played queue entries revealed",
  );
  await controller.page.send("Page.bringToFront");
  await controller.page.eval(`(() => {
    const handle = document.querySelector('[aria-label="Reorder First tone"]');
    window.__queueHandleBeforeMove = handle;
    handle.focus();
  })()`);
  for (const [key, code, number] of [
    [" ", "Space", 32],
    ["ArrowDown", "ArrowDown", 40],
    [" ", "Space", 32],
  ]) {
    await controller.page.send("Input.dispatchKeyEvent", {
      type: "keyDown",
      key,
      code,
      windowsVirtualKeyCode: number,
    });
    await controller.page.send("Input.dispatchKeyEvent", {
      type: "keyUp",
      key,
      code,
      windowsVirtualKeyCode: number,
    });
    await delay(250);
  }
  await until(
    () => playback?.trackIds[0] === tracks[1].id,
    "keyboard queue reordering reached the renderer",
  );
  assert.equal(
    await controller.page.eval(
      "window.__queueHandleBeforeMove === document.querySelector('[aria-label=\"Reorder First tone\"]')",
    ),
    true,
    "moving an occurrence preserves its DOM node",
  );
  await switchCatalogTab("albums");
  await navigate(`/albums/${albumId}`);
  await click(controller.page, "Play Test album");
  await until(
    () => playback?.collection?.kind === "album" && playback.collection.id === albumId,
    "the renderer reports the album that started its queue",
  );
  const playlistHref = `/playlists/${playlistId}`;
  await backToCatalog("albums");
  await switchCatalogTab("playlists");
  await until(
    () =>
      controller.page.eval(`Boolean(document.querySelector('#content a[href="${playlistHref}"]'))`),
    "the playlist is available in the catalog",
  );
  await navigate(playlistHref);
  await click(controller.page, "Play Test playlist");
  await until(
    () => playback?.collection?.kind === "playlist" && playback.collection.id === playlistId,
    "the renderer switches to a playlist with the same tracks",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 390,
    height: 460,
    deviceScaleFactor: 1,
    mobile: true,
  });
  await controller.page.eval("document.querySelector('#content').scrollTop = 10000");
  await until(
    () =>
      controller.page.eval(`(() => {
      const header = document.querySelector('[data-playlist-mobile-header]');
      return header?.innerText.trim() === "Test playlist" &&
        Math.abs(header.getBoundingClientRect().top - document.querySelector('#content').getBoundingClientRect().top) < 2;
    })()`),
    "the playlist name stays in the mobile header after scrolling",
  );
  await click(controller.page, "Back");
  await until(
    () =>
      controller.page.eval(
        'location.pathname === "/search" && location.search === "?tab=playlists"',
      ),
    "the mobile Back action returns to the playlist catalog",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 1440,
    height: 1000,
    deviceScaleFactor: 1,
    mobile: false,
  });
  await click(controller.page, "Open the full player");
  await until(
    () =>
      controller.page.eval(
        "Boolean(document.querySelector('[aria-label=\"Close the full player\"]'))",
      ),
    "lazy fullscreen player opened",
  );
  await until(
    () =>
      controller.page.eval(
        `document.querySelector('[role=dialog] a[href="${playlistHref}"]')?.textContent.trim() === "From playlist · Test playlist"`,
      ),
    "the fullscreen controller links to the actual playback source",
  );
  await until(
    () =>
      controller.page.eval(
        "Boolean(document.querySelector('canvas[data-player-effect][data-renderer]:not([data-renderer=\"unavailable\"])'))",
      ),
    "lazy effect renderer initialized",
  );
  assert.equal(
    await controller.page.eval("document.querySelectorAll('[role=dialog] .record').length"),
    1,
    "fullscreen mounts one responsive record",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 390,
    height: 844,
    deviceScaleFactor: 1,
    mobile: true,
  });
  await delay(800);
  assert.equal(
    await controller.page.eval("document.querySelectorAll('[role=dialog] .record').length"),
    1,
    "resizing preserves the same single record",
  );
  assert.equal(
    await controller.page.eval("document.querySelector('[role=dialog] .record').dataset.axis"),
    "responsive",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 1440,
    height: 1000,
    deviceScaleFactor: 1,
    mobile: false,
  });
  await click(controller.page, "Show lyrics");
  await until(
    () => controller.page.eval(`Boolean(document.querySelector('[data-lyric-index="19"]'))`),
    "timed lyrics are visible",
  );
  await controller.page.eval(`(() => {
    const lyrics = document.querySelector('[role="region"][aria-label="Lyrics"]');
    lyrics.dispatchEvent(new WheelEvent('wheel', { deltaY: 700, bubbles: true }));
    lyrics.scrollTo({ top: 700, behavior: "instant" });
  })()`);
  await renderer.page.eval(
    `[...document.querySelectorAll('audio')].find(audio => !audio.paused).currentTime = 25`,
  );
  await until(
    () =>
      controller.page.eval(
        `Boolean(document.querySelector('[data-lyric-index="5"][aria-current="true"]'))`,
      ),
    "lyric highlighting continues while browsing",
  );
  assert.equal(
    await controller.page.eval(
      `document.querySelector('[role="region"][aria-label="Lyrics"]').scrollTop`,
    ),
    700,
    "playback does not move the lyrics viewport while browsing",
  );
  await controller.page.eval(`[...document.querySelectorAll('[role=dialog] button')]
    .find(button => button.textContent.trim() === 'Back to current line').click()`);
  await until(
    () =>
      controller.page.eval(
        `document.querySelector('[role="region"][aria-label="Lyrics"]').scrollTop !== 700`,
      ),
    "the lyrics viewport follows playback again",
  );
  await click(controller.page, "Close the full player");
  await until(
    () => controller.page.eval("!document.querySelector('canvas[data-player-effect]')"),
    "fullscreen cleans up its effect canvas",
  );
  await controller.page.send("Emulation.setDeviceMetricsOverride", {
    width: 1440,
    height: 1000,
    deviceScaleFactor: 1,
    mobile: false,
  });
  const shot = await controller.page.send("Page.captureScreenshot", { format: "png" });
  await writeFile(join(artifacts, "controller.png"), Buffer.from(shot.data, "base64"));
  const rendererId = playback.deviceId;
  const rendererConnection = devices.get(rendererId).connectionId;
  const rendererUnavailable = () =>
    controller.page.eval(
      `Boolean(document.querySelector('footer [role="status"][title$=" is unavailable"]'))`,
    );
  devices.get(rendererId).response.end();
  await until(rendererUnavailable, "the controller shows the temporary loss of the renderer");
  await until(
    async () =>
      devices.has(rendererId) &&
      devices.get(rendererId).connectionId !== rendererConnection &&
      playback?.deviceId === rendererId &&
      !(await rendererUnavailable()),
    "the same renderer reconnects and playback controls recover",
  );
  assert.equal(await playing(controller.page), false, "reconnecting does not start local audio");

  const lastTrack = playback.trackIds[playback.index];
  const lastPosition = playback.positionSeconds;
  disableAutoTransfer = true;
  await delay(6000);
  const disconnectedAt = performance.now();
  await browserSession.send("Target.closeTarget", { targetId: renderer.targetId });
  await until(() => devices.size === 1, "renderer disconnected");
  await until(
    rendererUnavailable,
    "the disconnected renderer stays selected during the grace period",
  );
  await click(controller.page, "Pause");
  assert.equal(
    await rendererUnavailable(),
    true,
    "a remote command cannot bypass the grace period",
  );
  await delay(32_000);
  assert.equal(await playing(controller.page), false, "disabled transfer keeps local audio paused");
  assert.equal(
    await rendererUnavailable(),
    true,
    "disabled transfer keeps the remote device selected",
  );
  disableAutoTransfer = false;
  await until(
    () =>
      controller.page.eval(`[...document.querySelectorAll('audio')].some(audio =>
      audio.currentSrc.includes(${JSON.stringify(lastTrack)}) && !audio.paused &&
      audio.currentTime >= ${Math.max(0, lastPosition - 1)})`),
    "the controller resumes the same track and position locally",
  );
  assert.ok(performance.now() - disconnectedAt >= 30_000, "fallback waits at least 30 seconds");
  await click(controller.page, "Open the full player");
  await until(
    () =>
      controller.page.eval(
        `Boolean(document.querySelector('[role=dialog] a[href="${playlistHref}"]'))`,
      ),
    "local playback keeps its source after the renderer disconnects",
  );
  await click(controller.page, "Close the full player");
  const reportsAfterFailover = stateRequests();
  await delay(2200);
  assert.equal(stateRequests(), reportsAfterFailover, "reporting stops after the last peer leaves");
  const commandCount = commands.length;
  await click(controller.page, "Pause");
  await until(
    async () => !(await playing(controller.page)),
    "playback controls work locally after failover",
  );
  assert.equal(
    commands.length,
    commandCount,
    "local pause is never sent to the disconnected device",
  );
  assert.deepEqual(errors, [], "browser and API fixture should have no unhandled errors");
  console.log(
    JSON.stringify({
      passed: true,
      checks: [
        "fullscreen record transitions keep playback running",
        "queued pause/play events settle without feedback",
        "automatic track advance keeps playing",
        "pausing with Next on the last track preserves listening telemetry",
        "discovery",
        "playback reports begin at peer arrival and stop at peer departure",
        "mirrored player",
        "silent controller",
        "whole queue shuffle and sequential visible playback",
        "album and playlist header/card play-pause after shuffle",
        "pause",
        "next",
        "volume",
        "seek",
        "transfer here",
        "transfer back",
        "queue editing",
        "keyboard queue reorder and stable row identity",
        "lazy fullscreen and effects",
        "compact desktop navigation and a docked queue at 1120px",
        "single responsive record",
        "compact mobile playlist header",
        "playback source across remote queue changes and failover",
        "manual lyrics browsing and return to current line",
        "fullscreen cleanup",
        "recovery after a brief renderer disconnect",
        "30-second grace period before local playback after renderer disconnect",
        "account setting prevents automatic transfer after renderer disconnect",
        "disabling the experiment restores automatic transfer",
      ],
      screenshot: join(artifacts, "controller.png"),
    }),
  );
} catch (error) {
  console.error(error);
  console.error(
    JSON.stringify({
      errors,
      commands,
      playback,
      requests: Object.fromEntries(requests),
      artifacts,
    }),
  );
  await writeFile(join(artifacts, "next.log"), serverLog);
  await writeFile(join(artifacts, "browser.log"), browserLog);
  for (const [index, page] of sessions.entries()) {
    try {
      const shot = await page.send("Page.captureScreenshot", { format: "png" });
      await writeFile(join(artifacts, `failure-${index}.png`), Buffer.from(shot.data, "base64"));
      await writeFile(
        join(artifacts, `failure-${index}.txt`),
        await page.eval("location.href + '\\n' + document.body.innerText"),
      );
      console.error(
        await page.eval(
          "JSON.stringify([...document.querySelectorAll('audio')].map(a => ({src:a.currentSrc,paused:a.paused,time:a.currentTime,ready:a.readyState,network:a.networkState,error:a.error?.message})))",
        ),
      );
    } catch {
      /* A disconnected tab may no longer have a screenshot. */
    }
  }
  process.exitCode = 1;
} finally {
  for (const session of sessions) session.close();
  if (process.platform === "win32") {
    for (const child of [browser, next])
      if (child.pid && child.exitCode === null)
        spawnSync("taskkill", ["/PID", String(child.pid), "/T", "/F"], {
          windowsHide: true,
          stdio: "ignore",
        });
  } else {
    browser.kill();
    next.kill();
  }
  for (const device of devices.values()) device.response.end();
  for (const response of pending.values()) response.end();
  backend.closeAllConnections();
  backend.close();
}
