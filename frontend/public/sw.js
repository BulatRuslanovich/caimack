// SPDX-License-Identifier: AGPL-3.0-only

const SHELL_CACHE = "caimack-shell-v1";
const ASSET_CACHE = "caimack-assets-v2";
const IMAGE_CACHE = "caimack-images-v1";
const HLS_CACHE = "caimack-hls-v2";
const DATA_CACHE = "caimack-data-v2";
const AUDIOBOOK_CACHE = "caimack-audiobooks-v1";
const LEGACY_AUDIO_CACHE = "caimack-audio-v1";

const CACHE_DATABASE = "caimack-stream-cache";
const CACHE_STORE = "entries";
const CACHE_DATABASE_VERSION = 1;
const CACHE_BUDGET = 250 * 1024 * 1024;

const ENTRY_BUDGET = {
  [IMAGE_CACHE]: 600,
  [ASSET_CACHE]: 1024,
  [SHELL_CACHE]: 64,
  [DATA_CACHE]: 160,
};
// Keep hashed chunks used by live tabs, including tabs running an older build.
const clientAssets = new Map();

const OWN_CACHES = [SHELL_CACHE, ASSET_CACHE, IMAGE_CACHE, HLS_CACHE, DATA_CACHE, AUDIOBOOK_CACHE];
const DEV = self.location.search === "?dev";

const IMAGE = /^\/api\/(albums|artists|playlists|tracks)\/[0-9a-f-]+\/(cover|image)$/i;
const HLS = /^\/api\/tracks\/([0-9a-f-]+)\/hls\//i;

const VERSIONED_HLS = /\/hls\/[a-f0-9]{64}\/(low|normal)\/(index\.m3u8|media\.m4s)$/i;

const UNCACHEABLE_API =
  /^\/api\/(auth|me|connect|audiobooks|experiments|music(?:\/|$)|tracks\/[^/]+\/stream|playback\/|library\/(scan|enrichment)|integrations\/[^/]+\/imports(?:\/|$))/i;
const DOWNLOADED_CHAPTER = /^\/__caimack\/audiobooks\/[^/]+\/[^/]+\/audio\/[^/]+$/;

let maintenance = Promise.resolve();

let totalBytes = null;

self.addEventListener("install", () => self.skipWaiting());

self.addEventListener("activate", (event) => {
  event.waitUntil(
    (async () => {
      const names = await caches.keys();
      await Promise.all(
        names
          .filter((name) => name.startsWith("caimack-") && !OWN_CACHES.includes(name))
          .map((name) => caches.delete(name)),
      );

      await caches.delete(LEGACY_AUDIO_CACHE);
      await self.clients.claim();
    })(),
  );
});

self.addEventListener("message", (event) => {
  if (event.data?.type === "clear-stream-cache") {
    totalBytes = null;
    event.waitUntil(
      Promise.all([
        caches.delete(SHELL_CACHE),
        caches.delete(HLS_CACHE),
        caches.delete(DATA_CACHE),
        caches.delete(IMAGE_CACHE),
        deleteDatabase(CACHE_DATABASE),
        deleteDatabase("caimack-event-outbox-v1"),
      ]),
    );
  }
});

self.addEventListener("fetch", (event) => {
  const { request } = event;
  if (request.method !== "GET") return;

  const url = new URL(request.url);
  if (url.origin !== self.location.origin) return;

  if (DOWNLOADED_CHAPTER.test(url.pathname)) {
    event.respondWith(downloadedChapter(request));
    return;
  }

  const hlsMatch = HLS.exec(url.pathname);
  if (hlsMatch) {
    if (!url.pathname.endsWith("/hls/master.m3u8") && !VERSIONED_HLS.test(url.pathname)) return;
    const trackId = hlsMatch[1];
    event.respondWith(
      url.pathname.endsWith(".m3u8")
        ? playlist(event, request, trackId)
        : segment(event, request, trackId),
    );
    return;
  }

  if (IMAGE.test(url.pathname)) {
    event.respondWith(image(event, request));
    return;
  }

  if (url.pathname.startsWith("/api/")) {
    if (!UNCACHEABLE_API.test(url.pathname)) event.respondWith(data(event, request));
    return;
  }

  if (DEV && url.pathname.startsWith("/_next/")) return;

  if (url.pathname.startsWith("/_next/static/") || url.pathname.startsWith("/icons/")) {
    if (event.clientId) {
      const assets = clientAssets.get(event.clientId) ?? new Set();
      assets.add(request.url);
      clientAssets.set(event.clientId, assets);
    }
    event.respondWith(cacheFirst(event, request));
    return;
  }

  if (request.mode === "navigate") event.respondWith(shell(event, request));
});

async function downloadedChapter(request) {
  const cache = await caches.open(AUDIOBOOK_CACHE);
  const response = await cache.match(request.url);
  if (!response) return new Response(null, { status: 404 });

  const range = request.headers.get("Range");
  if (!range) return response;

  const blob = await response.blob();
  const bytes = /^bytes=(\d*)-(\d*)$/.exec(range);
  const start = bytes?.[1] ? Number(bytes[1]) : Math.max(0, blob.size - Number(bytes?.[2]));
  const end = bytes?.[1] && bytes[2] ? Math.min(Number(bytes[2]), blob.size - 1) : blob.size - 1;
  if ((!bytes?.[1] && !bytes?.[2]) || start > end || start >= blob.size) {
    return new Response(null, {
      status: 416,
      headers: { "Content-Range": `bytes */${blob.size}` },
    });
  }

  return new Response(blob.slice(start, end + 1, blob.type), {
    status: 206,
    headers: {
      "Accept-Ranges": "bytes",
      "Content-Range": `bytes ${start}-${end}/${blob.size}`,
      "Content-Length": String(end - start + 1),
    },
  });
}

async function playlist(event, request, trackId) {
  const cache = await openCache(HLS_CACHE);
  if (!cache) return fetch(request);
  // Only indexes inside a versioned directory are immutable.
  const immutable = VERSIONED_HLS.test(new URL(request.url).pathname);
  const saved = await cache.match(request, { ignoreVary: true });
  const response =
    immutable && saved
      ? null
      : await fetch(request, immutable ? {} : { cache: "no-cache" }).catch(() => null);
  if (!response) {
    if (saved) event.waitUntil(touch(request.url).catch(() => {}));
    return saved ?? Response.error();
  }
  if (response.status === 200) {
    event.waitUntil(store(cache, request, response.clone(), trackId).catch(() => {}));
  }
  return response;
}

async function segment(event, request, trackId) {
  const cache = await openCache(HLS_CACHE);
  if (!cache) return fetch(request);
  const range = request.headers.get("Range");
  const key = new URL(request.url);
  if (range) key.searchParams.set("range", range);

  const cached = await cache.match(key.href, { ignoreVary: true });
  const ifRange = range && request.headers.get("If-Range");
  const usable =
    cached && (!ifRange || (ifRange.startsWith('"') && cached.headers.get("ETag") === ifRange));
  if (usable) {
    event.waitUntil(touch(key.href).catch(() => {}));
    return range ? new Response(cached.body, { status: 206, headers: cached.headers }) : cached;
  }

  const response = await fetch(request);
  if (!response.body || response.status !== (range ? 206 : 200)) return response;

  // Keep one reader so aborting a standby request also stops its cache fill.
  const chunks = [];
  const headers = response.headers;
  const expected = headers.has("Content-Encoding") ? 0 : Number(headers.get("Content-Length"));
  let received = 0;
  const stream = new TransformStream({
    transform(chunk, controller) {
      chunks.push(chunk);
      received += chunk.byteLength;
      controller.enqueue(chunk);
    },
    flush() {
      if (expected > 0 && received !== expected) throw new Error("Incomplete HLS segment");
    },
  });
  event.waitUntil(
    response.body
      .pipeTo(stream.writable)
      .then(() =>
        store(cache, new Request(key.href), new Response(new Blob(chunks), { headers }), trackId),
      )
      .catch(() => {}),
  );
  return new Response(stream.readable, { status: response.status, headers });
}

async function store(cache, request, response, trackId) {
  const measured = response.clone();
  const fromHeader = Number(measured.headers.get("Content-Length") ?? 0);
  const bytes = fromHeader > 0 ? fromHeader : (await measured.arrayBuffer()).byteLength;
  // Serialize replacement accounting with eviction, including concurrent segment writes.
  const save = async () => {
    const previous = await getEntry(request.url);
    const total = await knownTotal();
    await cache.put(request, response);
    await putEntry({ url: request.url, trackId, bytes, touchedAt: Date.now() });
    totalBytes = total - (previous?.bytes ?? 0) + bytes;
    await enforceBudget();
  };
  const saved = maintenance.then(save, save);
  maintenance = saved.catch(() => {
    totalBytes = null;
  });
  await saved;
}

async function knownTotal() {
  if (totalBytes === null) {
    const entries = await allEntries();
    totalBytes = entries.reduce((sum, entry) => sum + entry.bytes, 0);
  }
  return totalBytes;
}

async function enforceBudget() {
  if ((await knownTotal()) <= CACHE_BUDGET) return;
  totalBytes = await evict();
}

async function evict() {
  const entries = await allEntries();
  let total = entries.reduce((sum, entry) => sum + entry.bytes, 0);
  if (total <= CACHE_BUDGET) return total;

  const cache = await caches.open(HLS_CACHE);
  const groups = new Map();

  for (const entry of entries) {
    const group = groups.get(entry.trackId) ?? { touchedAt: 0, entries: [] };
    group.touchedAt = Math.max(group.touchedAt, entry.touchedAt);
    group.entries.push(entry);
    groups.set(entry.trackId, group);
  }

  const oldestFirst = [...groups.values()].sort((left, right) => left.touchedAt - right.touchedAt);

  for (const group of oldestFirst) {
    for (const entry of group.entries) {
      await cache.delete(entry.url, { ignoreVary: true });
      await deleteEntry(entry.url);
      total -= entry.bytes;
    }
    if (total <= CACHE_BUDGET) return total;
  }

  return total;
}

async function openCache(name) {
  try {
    return await caches.open(name);
  } catch {
    return null;
  }
}

function save(event, cache, name, request, response) {
  if (!cache || !response.ok) return;
  event.waitUntil(
    (async () => {
      await cache.put(request, response.clone());
      await trimEntries(cache, name);
    })().catch(() => {}),
  );
}

async function data(event, request) {
  const cache = await openCache(DATA_CACHE);
  try {
    const response = await fetch(request);
    save(event, cache, DATA_CACHE, request, response);
    return response;
  } catch {
    return (await cache?.match(request, { ignoreVary: true })) ?? Response.error();
  }
}

async function cacheFirst(event, request) {
  const cache = await openCache(ASSET_CACHE);
  const cached = await cache?.match(request).catch(() => null);
  if (cached) return cached;
  const response = await fetch(request);
  save(event, cache, ASSET_CACHE, request, response);
  return response;
}

async function image(event, request) {
  const cache = await openCache(IMAGE_CACHE);
  try {
    const response = await fetch(new Request(request, { cache: "no-cache" }));
    save(event, cache, IMAGE_CACHE, request, response);
    return response;
  } catch {
    return (await cache?.match(request)) ?? Response.error();
  }
}

async function shell(event, request) {
  const url = new URL(request.url);
  const catalog = url.pathname === "/audiobooks";
  const cache = await openCache(SHELL_CACHE);
  if (!cache) return fetch(request);
  const match = (key) => cache.match(key, { ignoreVary: true });
  try {
    const response = await fetch(request);
    if (response.ok && (!catalog || !response.redirected)) {
      save(event, cache, SHELL_CACHE, request, response);
    }
    return response;
  } catch {
    const exact = await match(request);
    if (exact && (!catalog || !exact.redirected)) return exact;
    if (catalog && url.search) {
      // Downloads made before the catalog URL changed can use their saved page.
      const oldCatalog = await match("/audiobooks");
      if (oldCatalog && !oldCatalog.redirected) return oldCatalog;
    }
    return (await match("/")) ?? Response.error();
  }
}

async function pinnedPages() {
  const paths = new Set(["/", "/audiobooks", "/audiobooks?view=catalog"]);
  if (!(await caches.has(AUDIOBOOK_CACHE))) return new Set([self.location.origin + "/"]);
  const books = await caches.open(AUDIOBOOK_CACHE);
  for (const key of await books.keys()) {
    const match = /^\/__caimack\/audiobooks\/[^/]+\/([^/]+)\/book$/.exec(new URL(key.url).pathname);
    if (match) paths.add("/audiobooks/" + match[1]);
  }
  return new Set([...paths].map((path) => new URL(path, self.location.origin).href));
}

async function protectedAssets() {
  const live = new Set(
    (await self.clients.matchAll({ includeUncontrolled: true })).map((client) => client.id),
  );
  const keep = new Set();
  for (const [id, assets] of clientAssets) {
    if (!live.has(id)) clientAssets.delete(id);
    else for (const url of assets) keep.add(url);
  }
  // Downloaded book pages can outlive a deployment and reference older hashes.
  const shell = await caches.open(SHELL_CACHE);
  const pages = await pinnedPages();
  for (const key of (await shell.keys()).filter((key) => pages.has(key.url))) {
    const page = await shell.match(key, { ignoreVary: true });
    if (!page) continue;
    const html = await page.text();
    for (const [, path] of html.matchAll(/(?:src|href)=["'](\/_next\/static\/[^"']+)["']/g))
      keep.add(new URL(path, self.location.origin).href);
  }
  return keep;
}

async function trimEntries(cache, name) {
  const budget = ENTRY_BUDGET[name];
  const keys = await cache.keys();
  if (keys.length <= budget) return;
  const keep =
    name === ASSET_CACHE
      ? await protectedAssets()
      : name === SHELL_CACHE
        ? await pinnedPages()
        : null;
  const disposable = keys.filter((key) => !keep?.has(key.url));
  for (const key of disposable.slice(0, Math.max(0, disposable.length - budget))) {
    await cache.delete(key);
  }
}

function openDatabase() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(CACHE_DATABASE, CACHE_DATABASE_VERSION);
    request.onupgradeneeded = () => {
      if (!request.result.objectStoreNames.contains(CACHE_STORE)) {
        request.result.createObjectStore(CACHE_STORE, { keyPath: "url" });
      }
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function withStore(mode, action) {
  const database = await openDatabase();
  return new Promise((resolve, reject) => {
    const transaction = database.transaction(CACHE_STORE, mode);
    const request = action(transaction.objectStore(CACHE_STORE));
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    transaction.oncomplete = () => database.close();
  });
}

function putEntry(entry) {
  return withStore("readwrite", (store) => store.put(entry));
}

function getEntry(url) {
  return withStore("readonly", (store) => store.get(url));
}

function deleteEntry(url) {
  return withStore("readwrite", (store) => store.delete(url));
}

function allEntries() {
  return withStore("readonly", (store) => store.getAll());
}

async function touch(url) {
  const entry = await withStore("readonly", (store) => store.get(url));
  if (entry) await putEntry({ ...entry, touchedAt: Date.now() });
}

function deleteDatabase(name) {
  return new Promise((resolve) => {
    const request = indexedDB.deleteDatabase(name);
    request.onsuccess = () => resolve();
    request.onerror = () => resolve();
    request.onblocked = () => resolve();
  });
}
