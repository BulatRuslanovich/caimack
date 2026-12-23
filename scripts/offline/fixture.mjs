// SPDX-License-Identifier: AGPL-3.0-only
// Disposable integration fixture. Bind the container ports to loopback only.
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { gzipSync } from "node:zlib";

const audio = readFileSync(
  new URL(
    "../../android/app/src/androidTest/assets/sync/tone.mp3",
    import.meta.url,
  ),
);
const cover = readFileSync(
  new URL("../../frontend/public/cats/02.jpg", import.meta.url),
);
const sha = (data) => createHash("sha256").update(data).digest("hex");
const id = (n) => String(n).padStart(8, "0") + "-aaaa-4000-bbbb-222222222222";
const serverId = id(1),
  createdAt = "2026-01-02T00:00:00Z";
const user = { id: id(2), username: "tester" };
const second = { id: id(3), username: "owner" };
const count = Number(process.env.TRACKS || 2500);
const first = 10000;
const artist = {
  id: id(4),
  name: "Test Artist",
  trackCount: count,
  hasImage: true,
};
const pair = [id(first), id(first + count - 1)];
const album = {
  id: id(5),
  title: "Test Album",
  artistId: artist.id,
  artistName: artist.name,
  trackCount: count,
  hasCover: true,
  createdAt,
};
const playlist = {
  id: id(6),
  name: "Shared",
  ownerId: second.id,
  ownerName: second.username,
  isPublic: true,
  trackCount: 2,
  hasCover: true,
  createdAt,
  updatedAt: createdAt,
};
const assets = [
  "artists/" + artist.id + "/image",
  "albums/" + album.id + "/cover",
  "playlists/" + playlist.id + "/cover",
].map((path) => ({ path: "api/" + path, version: sha(cover) }));
const baseHash = sha(audio);
const extra = Buffer.concat(Array.from({ length: 16 }, () => audio));
const extraHash = sha(extra);
const indexes = Array.from({ length: count }, (_, n) => id(first + n));
const vectorData = Buffer.from(
  JSON.stringify({
    protocol: 1,
    items: indexes.map((trackId) => ({
      trackId,
      dimension: 32,
      vector: Array.from({ length: 32 }, (_, i) => (i + 1) / 64),
    })),
  }),
);
const vectorVersion = sha(vectorData);
const text = "These lines belong to a synthetic traffic fixture. ";
const lyrics = Object.fromEntries(
  indexes.map((trackId, index) => [
    trackId,
    {
      trackId,
      plain: text.repeat(10) + index,
      source: "Manual",
      lines: Array.from({ length: 10 }, (_, i) => ({
        at: i * 200,
        text: text + i,
      })),
    },
  ]),
);
const waveforms = Object.fromEntries(
  indexes.map((key, index) => [
    key,
    {
      version: 4,
      peaks: Array.from({ length: 256 }, (_, i) => (index + i * 73) % 256),
    },
  ]),
);
let stage = "first",
  mode = "plain",
  broken = false,
  transport = null;
let snapshotBuilds = 0;
let repeatedAudio = 0;
const delivered = new Set();
const track = (key, liked) => ({
  id: key,
  title: "Track " + key.slice(0, 8),
  artistId: artist.id,
  artistName: artist.name,
  albumId: album.id,
  albumTitle: album.title,
  createdAt,
  durationSeconds: 2,
  hasCover: true,
  hasLyrics: true,
  isFavorite: liked,
  mediaVersion: baseHash,
});
function state() {
  const liked = !["first", "idle"].includes(stage);
  const added = ["add", "break", "resume"].includes(stage);
  const more = ["break", "resume"].includes(stage);
  const keys = [...indexes];
  if (added) keys.push(id(first + count));
  if (more) keys.push(id(first + count + 1));
  const status = {
    serverId,
    userId: user.id,
    statusVersion: 1,
    catalogRevision: more ? "c3" : added ? "c2" : "c1",
    stateRevision: liked ? "s2" : "s1",
  };
  const members = liked ? [...pair].reverse() : pair;
  const personal = {
    user,
    settings: { quality: "Original" },
    recent: liked ? [pair[0]] : [],
    savedLibrary: [{ id: playlist.id, kind: "playlist", createdAt }],
    libraryFolders: [],
    libraryOrder: {},
    playlists: [playlist],
    playlistTracks: { [playlist.id]: members },
    playlistTrackAddedAt: {
      [playlist.id]: Object.fromEntries(members.map((key) => [key, createdAt])),
    },
    recommendationsEnabled: true,
    mixes: {
      daily: {
        tracks: members.map((key) => track(key, liked && key === pair[0])),
      },
    },
    radio: { tracks: [] },
    feed: { blocks: [] },
  };
  return { status, personal, keys, liked, more };
}
function exported(path) {
  const { status, personal, keys, liked, more } = state();
  if (path === "state")
    return {
      protocol: 1,
      ...status,
      ...personal,
      favoriteIds: liked ? [pair[0]] : [],
      playlistAssets: assets.slice(2),
    };
  const tracks = keys.map((key) => track(key, liked && key === pair[0]));
  if (more) tracks.at(-1).mediaVersion = extraHash;
  const files = tracks.map(({ id, mediaVersion }) => ({
    id,
    fileHash: mediaVersion,
    audioVersion: mediaVersion,
    size: mediaVersion === extraHash ? extra.length : audio.length,
    extension: "mp3",
  }));
  return {
    protocol: 1,
    serverId,
    generatedAt: createdAt,
    ...personal,
    artists: [artist],
    albums: [album],
    genres: [],
    tracks,
    files,
    lyrics,
    waveforms,
    assets,
    vectorVersion,
  };
}
const service = createServer((request, response) => {
  const url = new URL(request.url, "http://fixture.invalid");
  const path = url.pathname;
  const send = (
    bytes,
    type = "application/json",
    status = 200,
    headers = {},
  ) => {
    if (!Buffer.isBuffer(bytes)) bytes = Buffer.from(JSON.stringify(bytes));
    response.writeHead(status, {
      "Content-Type": type,
      "Content-Length": bytes.length,
      ...headers,
    });
    response.end(bytes);
  };
  if (path === "/api/fixture") {
    transport = url.searchParams.get("transport");
    const next = url.searchParams.get("stage");
    if (next) {
      if (!["first", "idle", "like", "add", "break", "resume"].includes(next))
        return send({}, "application/json", 400);
      if (next === "first") {
        broken = false;
        delivered.clear();
      }
      snapshotBuilds = 0;
      repeatedAudio = 0;
      stage = next;
      mode = url.searchParams.get("mode") || "plain";
    }
    return send({
      user,
      second,
      serverId,
      trackId: id(first),
      stage,
      mode,
      count,
      broken,
      snapshotBuilds,
      repeatedAudio,
    });
  }
  const redirect = () =>
    send({}, "application/json", 307, {
      Location: "http://other.invalid/api/redirected",
    });
  if (path === "/api/auth/refresh") {
    if (transport === "refreshRedirect") return redirect();
    if (transport === "refreshOther")
      return send(second, "application/json", 200, {
        "Set-Cookie": "ms_access=other",
      });
    if (transport === "refreshBusy")
      return send({}, "application/json", 429, { "Retry-After": "120" });
    return send({}, "application/json", 401);
  }
  if (path === "/api/sync/status" && transport) {
    if (transport === "redirect") return redirect();
    if (transport === "legacy") return send({}, "application/json", 404);
    return send({}, "application/json", 401);
  }
  if (path === "/api/sync/actions" && request.method === "POST") {
    let payload = "";
    request.setEncoding("utf8");
    request.on("data", (chunk) => {
      if (payload.length < 65536) payload += chunk;
    });
    request.on("end", () => {
      try {
        const batch = JSON.parse(payload);
        if (batch.serverId !== serverId || batch.userId !== user.id)
          return send({}, "application/json", 409);
        const results = batch.actions.map(({ id }) => ({
          id,
          status: "applied",
        }));
        stage = "like";
        send({ results });
      } catch {
        send({}, "application/json", 400);
      }
    });
    return;
  }
  if (path === "/api/auth/me") return send(user);
  if (path === "/api/sync/identity") return send({ serverId, userId: user.id });
  if (path === "/api/sync/status") return send(state().status);
  if (path === "/api/sync/snapshot" || path === "/api/sync/state") {
    const { status } = state();
    if (
      path.endsWith("state") &&
      url.searchParams.get("catalogRevision") !== status.catalogRevision
    )
      return send({}, "application/json", 412);
    const headers = {
      "X-Caimack-Catalog-Revision": status.catalogRevision,
      "X-Caimack-State-Revision": status.stateRevision,
    };
    if (path.endsWith("snapshot")) snapshotBuilds++;
    const body = Buffer.from(JSON.stringify(exported(path.split("/").at(-1))));
    if (
      mode === "gzip" &&
      request.headers["accept-encoding"]?.includes("gzip")
    ) {
      headers["Content-Encoding"] = "gzip";
      return send(gzipSync(body), "application/json", 200, headers);
    }
    return send(body, "application/json", 200, headers);
  }
  if (path === "/api/sync/vectors")
    return send(vectorData, "application/json", 200, {
      ETag: '"' + vectorVersion + '"',
    });
  if (assets.some((asset) => "/" + asset.path === path))
    return send(cover, "image/jpeg", 200, { ETag: '"' + sha(cover) + '"' });
  if (path.endsWith("/tags")) {
    const last = path.includes(id(first + count + 1)),
      version = last ? extraHash : baseHash;
    return send({
      fileHash: version,
      audioVersion: version,
      prefix: "",
      suffix: "",
      payloadSize: last ? extra.length : audio.length,
    });
  }
  if (path.endsWith("/audio")) {
    const last = path.includes(id(first + count + 1)),
      bytes = last ? extra : audio,
      version = last ? extraHash : baseHash;
    if (url.searchParams.get("version") !== version)
      return send({}, "application/json", 412);
    const from = Number(
      request.headers.range?.match(/^bytes=(\d+)-/)?.[1] || 0,
    );
    const headers = { "Accept-Ranges": "bytes", ETag: '"' + version + '"' };
    if (last && stage === "break") {
      if (broken)
        return send({}, "application/json", 503, { "Retry-After": "1" });
      broken = true;
      response.writeHead(200, {
        ...headers,
        "Content-Type": "audio/mpeg",
        "Content-Length": bytes.length,
      });
      response.write(bytes.subarray(0, bytes.length / 2));
      setTimeout(() => response.destroy(), 250);
      return;
    }
    if (from)
      headers["Content-Range"] =
        "bytes " + from + "-" + (bytes.length - 1) + "/" + bytes.length;
    if (delivered.has(path)) repeatedAudio++;
    delivered.add(path);
    return send(bytes.subarray(from), "audio/mpeg", from ? 206 : 200, headers);
  }
  return send({}, "application/json", 404);
});
service.listen(
  Number(process.env.PORT || 8080),
  process.env.HOST || "127.0.0.1",
);
