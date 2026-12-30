// SPDX-License-Identifier: AGPL-3.0-only
import { createHash } from "node:crypto";
import { gzipSync } from "node:zlib";
import { createServer } from "node:http";

export const serverId = "aaaaaaa1-0000-4000-8000-000000000001";
export const user = {
  id: "bbbbbbb2-0000-4000-8000-000000000002",
  username: "tester",
  isAdmin: false,
};
export const albumId = "eeeeeee5-0000-4000-8000-000000000005";
export const track = {
  id: "ccccccc3-0000-4000-8000-000000000003",
  title: "Offline Track",
  artistId: "ddddddd4-0000-4000-8000-000000000004",
  artistName: "Test Artist",
  originalFileName: "fixture.wav",
  durationSeconds: 4,
  hasCover: false,
  hasLyrics: true,
  isFavorite: false,
  createdAt: "2026-01-01T00:00:00Z",
};

const sha = (bytes) => createHash("sha256").update(bytes).digest("hex");
const wave = () => {
  const length = 8000 * 4 * 2;
  const buffer = Buffer.alloc(44 + length);
  buffer.write("RIFF");
  buffer.writeUInt32LE(buffer.length - 8, 4);
  buffer.write("WAVEfmt ", 8);
  buffer.writeUInt32LE(16, 16);
  buffer.writeUInt16LE(1, 20);
  buffer.writeUInt16LE(1, 22);
  buffer.writeUInt32LE(8000, 24);
  buffer.writeUInt32LE(16000, 28);
  buffer.writeUInt16LE(2, 32);
  buffer.writeUInt16LE(16, 34);
  buffer.write("data", 36);
  buffer.writeUInt32LE(length, 40);
  return buffer;
};

export async function fixture({ trackCount = 1, isAdmin = false } = {}) {
  const account = { ...user, isAdmin };
  const state = {
    online: true,
    routes: [],
    stateRevision: "s1",
    catalogRevision: "c1",
    gzip: false,
    traffic: [],
    tag: "first",
    present: true,
    favorite: false,
    malformed: false,
    quality: "Original",
    timeZone: "UTC",
    audioRequests: [],
    vectorRequests: [],
    vectorVersion: sha("empty vectors"),
    streamRequests: [],
    hlsPrefix: "c".repeat(64) + "/",
    hlsStatuses: [],
    masterRequests: 0,
    actions: new Map(),
    interrupted: false,
    streamGate: null,
    loseReceipt: false,
    wave: wave(),
  };
  const payload = Buffer.from("stable encoded music data");
  const data = () => Buffer.concat([Buffer.from(state.tag), payload]);
  const file = () => ({
    id: track.id,
    audioVersion: sha(payload),
    fileHash: sha(data()),
    size: data().length,
    extension: "mp3",
  });
  const currentTrack = () => ({ ...track, isFavorite: state.favorite });
  const otherTracks = Array.from({ length: trackCount - 1 }, (_, index) => ({
    ...track,
    id: `ccccccc4-0000-4000-8000-${String(index + 1).padStart(12, "0")}`,
    title: `Catalog track ${index + 2}`,
  }));
  const album = {
    id: albumId,
    title: "Test Album",
    artistId: track.artistId,
    artistName: track.artistName,
    hasCover: false,
    trackCount: 1,
    durationSeconds: track.durationSeconds,
    createdAt: track.createdAt,
  };
  const albums = [
    album,
    {
      ...album,
      id: "eeeeeee6-0000-4000-8000-000000000006",
      title: "Another Album",
    },
  ];
  const artist = {
    id: track.artistId,
    name: track.artistName,
    albumCount: 1,
    trackCount: 1,
    hasImage: false,
  };
  const artists = [
    artist,
    {
      ...artist,
      id: "ddddddd5-0000-4000-8000-000000000005",
      name: "Another Artist",
    },
  ];
  const playlist = {
    id: "bbbbbbb2-0000-4000-8000-000000000002",
    name: "Test Playlist",
    ownerId: user.id,
    ownerName: user.username,
    isPublic: false,
    trackCount: 1,
    durationSeconds: track.durationSeconds,
    hasCover: false,
    createdAt: track.createdAt,
    updatedAt: track.createdAt,
  };
  const yearId = "bbbbbbb2-0000-4000-8000-000000000003";
  const yearTracks = () => [...otherTracks.slice(0, 1), currentTrack()];
  const genre = { id: "rock", name: "Rock", trackCount, coverAlbumIds: [] };
  const text = {
    trackId: track.id,
    plain: "hello",
    source: "Manual",
    lines: [{ at: 100, text: "hello" }],
  };
  const pagina = (items) => ({
    items,
    page: 1,
    pageSize: 100,
    total: items.length,
    totalPages: 1,
  });
  const cookies = [
    "ms_access=fixture-token; Path=/; HttpOnly; Expires=Fri, 01 Jan 2038 00:00:00 GMT",
    "ms_refresh=fixture-refresh; Path=/; HttpOnly; Expires=Fri, 01 Jan 2038 00:00:00 GMT",
  ];
  const service = createServer(async (request, response) => {
    if (!state.online) return request.destroy();
    const url = new URL(request.url, "http://127.0.0.1");
    const path = url.pathname;
    state.routes.push(path);
    const revisions = {
      statusVersion: 1,
      serverId: state.serverId ?? serverId,
      userId: user.id,
      stateRevision: state.stateRevision,
      catalogRevision: state.catalogRevision,
    };
    const personal = {
      user: account,
      settings: {
        quality: state.quality,
        timeZone: state.timeZone,
        disableAutoTransfer: false,
      },
      recent: [],
      savedLibrary: [],
      libraryFolders: [],
      libraryOrder: {},
      playlists: state.playlists ?? [],
      playlistTracks: state.playlistTracks ?? {},
      playlistTrackAddedAt: {},
      recommendationsEnabled: false,
      mixes: {},
      radio: { tracks: [] },
      feed: { blocks: [] },
    };
    const json = (value, status = 200, extra) => {
      const gzip = state.gzip && request.headers["accept-encoding"] === "gzip";
      response.writeHead(status, {
        "Content-Type": "application/json",
        ...(gzip && { "Content-Encoding": "gzip" }),
        ...extra,
      });
      const body = JSON.stringify(value);
      if (path === "/api/sync/snapshot" && state.truncated) {
        const partial = body.slice(0, -1);
        if (state.truncated === "disconnect")
          return response.write(partial, () => response.destroy());
        return response.end(partial);
      }
      const bytes = gzip ? gzipSync(body) : Buffer.from(body);
      state.traffic.push({
        path,
        wire: bytes.length,
        decoded: Buffer.byteLength(body),
      });
      response.end(state.badGzip && gzip ? bytes.subarray(0, -2) : bytes);
    };
    const bytes = (buffer, list, type) => {
      const etag = '"' + sha(buffer) + '"';
      const start = /^bytes=(\d+)-$/.exec(request.headers.range ?? "")?.[1];
      list.push(request.headers.range ?? null);
      if (start && state.rejectRange) {
        response.writeHead(416, {
          "Content-Range": "bytes */" + buffer.length,
        });
        return response.end();
      }
      if (start && Number(start) < buffer.length && !state.ignoreRange) {
        response.writeHead(206, {
          ETag: state.badVersion ? '"different"' : etag,
          "Content-Type": type,
          "Content-Length": buffer.length - Number(start),
          "Content-Range": state.badRange
            ? "bytes 0-5/6"
            : `bytes ${start}-${buffer.length - 1}/${buffer.length}`,
        });
        response.end(buffer.subarray(Number(start)));
      } else {
        const gate = list === state.streamRequests && state.streamGate;
        response.writeHead(200, {
          ETag: etag,
          "Content-Type": type,
          ...(!gate?.unknownSize && { "Content-Length": buffer.length }),
        });
        if (state.cutAudio && list === state.audioRequests) {
          const cut = state.cutAudio;
          state.cutAudio = null;
          response.write(buffer.subarray(0, 8));
          void cut.then(() => response.destroy());
        } else if (gate) {
          state.streamGate = null;
          response.write(buffer.subarray(0, 4096));
          void gate.release.then(() => response.end(buffer.subarray(4096)));
        } else if (state.interrupted && list === state.streamRequests) {
          state.interrupted = false;
          response.write(buffer.subarray(0, 4096));
          setTimeout(() => response.destroy(), 100);
        } else response.end(buffer);
      }
    };
    if (path === "/api/auth/login") {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const parsed = JSON.parse(Buffer.concat(chunks));
      return parsed.username === "tester" && parsed.password === "test-password"
        ? json(account, 200, { "Set-Cookie": cookies })
        : json({ detail: "Incorrect credentials" }, 401);
    }
    if (path === "/api/auth/refresh") {
      if (state.refresh === "redirect")
        return response.writeHead(307, { Location: "/api/elsewhere" }).end();
      if (state.refresh === "other")
        return json({ ...account, id: track.id }, 200, {
          "Set-Cookie": "ms_access=other",
        });
      if (state.refresh === "busy")
        return json({}, 429, { "Retry-After": "120" });
      return request.headers.cookie?.includes("ms_refresh=fixture-refresh")
        ? json(account, 200, { "Set-Cookie": cookies })
        : json({ detail: "Signed out" }, 401);
    }
    if (
      path === "/api/auth/me" &&
      !request.headers.cookie?.includes("ms_access=fixture-token")
    )
      return response.writeHead(401).end();
    if (!request.headers.cookie?.includes("ms_access=fixture-token"))
      return json({ detail: "Signed out" }, 401);
    if (path === "/api/auth/me") return json(account);
    if (path === "/api/auth/logout") return response.writeHead(204).end();
    if (path === "/api/config")
      return json({
        recommendationsEnabled: false,
        accessTokenMinutes: 15,
        integrations: ["yandex", "vk"],
      });
    if (path === "/api/me/library" && request.method === "GET")
      return json(personal.savedLibrary);
    if (path === "/api/me/settings") {
      if (request.method === "PUT") {
        const chunks = [];
        for await (const chunk of request) chunks.push(chunk);
        const changes = JSON.parse(Buffer.concat(chunks));
        state.quality = changes.quality ?? state.quality;
        state.timeZone = changes.timeZone ?? state.timeZone;
      }
      return json({
        quality: state.quality,
        timeZone: state.timeZone,
        disableAutoTransfer: false,
      });
    }
    if (path === "/api/home/feed" || path === "/api/library/overview") {
      const stats = {
        trackCount: state.present ? trackCount : 0,
        albumCount: 0,
        totalDurationSeconds: state.present
          ? track.durationSeconds * trackCount
          : 0,
        totalBytes: state.wave.length,
        freeBytes: 0,
        favoriteCount: Number(state.favorite),
      };
      return json(
        path === "/api/home/feed"
          ? {
              // Keep the downloaded track out of the online shelf so the offline
              // restart still exercises the Downloads fallback.
              blocks:
                state.present && otherTracks.length
                  ? [
                      {
                        key: "topTracks",
                        baseKey: "topTracks",
                        zone: "Browse",
                        layout: "Chart",
                        tracks: otherTracks.slice(0, 10),
                      },
                    ]
                  : [],
              stats,
            }
          : {
              stats,
              recentTracks: [],
              recentAlbums: [album],
              recentArtists: [artist],
              topGenres: [genre],
            },
      );
    }
    if (path === "/api/tracks") {
      const items = state.present ? [currentTrack(), ...otherTracks] : [];
      const page = Number(url.searchParams.get("page")) || 1;
      const pageSize = Number(url.searchParams.get("pageSize")) || 100;
      return json({
        items: items.slice((page - 1) * pageSize, page * pageSize),
        page,
        pageSize,
        total: items.length,
        totalPages: Math.ceil(items.length / pageSize),
      });
    }
    if (path === "/api/search/popular")
      return json({
        tracks: state.present
          ? [currentTrack(), ...otherTracks].slice(0, 10)
          : [],
        albums: albums.slice(0, 5),
        artists: artists.slice(0, 5),
      });
    if (path === "/api/search") {
      const first = currentTrack();
      return json({
        tracks: [first, ...otherTracks.slice(0, 5)],
        albums,
        artists,
        genres: [genre],
        top: { kind: "Track", track: first },
      });
    }
    if (path === "/api/genres") return json([genre]);
    if (path === "/api/genres/rock/tracks")
      return json(pagina([currentTrack()]));
    if (path === "/api/albums/" + albumId)
      return json({
        id: albumId,
        title: "Test Album",
        artistId: track.artistId,
        artistName: track.artistName,
        hasCover: false,
        durationSeconds: track.durationSeconds,
        tracks: [currentTrack()],
      });
    if (path === "/api/albums") return json(pagina(albums));
    if (path === "/api/artists") return json(pagina(artists));
    if (path === "/api/me/year-recap" && request.method === "POST") {
      const year = 2026;
      const firstDate = "2026-01-01";
      return json({
        story: {
          year,
          fromDate: firstDate,
          toDate: "2026-12-01",
          firstDate,
          firstTrack: currentTrack(),
          listenedSeconds: 240,
          distinctTracks: yearTracks().length,
          distinctArtists: 1,
          distinctGenres: 0,
          topTracks: yearTracks().map((track) => ({
            track,
            plays: 10,
            firstDate,
          })),
          topArtists: [],
          topAlbums: [],
          topGenres: [],
          discoveries: [],
          galaxy: [],
          decade: null,
          listeningAge: null,
          daySeconds: [240],
          busiestDay: firstDate,
          streak: 1,
        },
        playlists: [
          {
            year,
            id: yearId,
            trackCount: yearTracks().length,
            hasCover: false,
          },
        ],
      });
    }
    if (path === "/api/playlists/" + yearId) {
      const tracks = yearTracks();
      return json({
        ...playlist,
        id: yearId,
        name: "My Top Songs 2026",
        tracks,
        trackCount: tracks.length,
      });
    }
    if (path === "/api/playlists") return json([playlist]);
    if (path === "/api/playlists/public")
      return json([{ ...playlist, name: "Public Playlist", isPublic: true }]);
    if (path === "/api/tracks/upload") {
      request.resume();
      const fileName = decodeURIComponent(request.headers["x-file-name"] ?? "");
      return json(
        {
          uploaded: [],
          failed: [
            { fileName, code: "conflict", reason: "Already in library" },
          ],
        },
        409,
      );
    }
    if (path === "/api/music/imports") return json([]);
    if (path === "/api/music/sources")
      return json([
        {
          id: "yandex",
          name: "Yandex Music",
          capabilities: {
            tracks: true,
            albums: true,
            playlist: true,
            audio: true,
          },
          status: "ready",
          audioStatus: "ready",
        },
      ]);
    if (path === "/api/music/search")
      return json(
        {
          source: "yandex",
          groups: [
            [
              {
                source: "yandex",
                id: "1",
                title: "Yandex Track",
                artist: artist.name,
                duration: 65,
              },
            ],
            [
              {
                source: "yandex",
                id: "2",
                title: "Another Yandex Track",
                artist: artist.name,
                duration: 185,
              },
            ],
          ],
        },
        200,
        { "Content-Type": "application/x-ndjson" },
      );
    if (path === "/api/favorites")
      return json(pagina(state.favorite ? [currentTrack()] : []));
    if (path === "/api/sync/status")
      return json(revisions, state.statusCode ?? 200);
    if (path === "/api/sync/state") {
      if (url.searchParams.get("catalogRevision") !== state.catalogRevision)
        return json({}, 412);
      if (state.conflict) {
        state.conflict = false;
        state.catalogRevision += "x";
        return json({}, 412);
      }
      return json({
        ...revisions,
        ...personal,
        favoriteIds: state.favorite ? [track.id] : [],
        playlistAssets: [],
        ...state.override,
      });
    }
    if (path === "/api/sync/snapshot")
      return json(
        {
          protocol: 1,
          serverId,
          ...personal,
          tracks: state.present ? [currentTrack()] : [],
          files: state.present && !state.malformed ? [file()] : [],
          albums: [],
          artists: [],
          genres: [],
          generatedAt: "2026-01-01T00:00:00Z",
          assets: state.assets ?? [],
          vectorVersion: state.vectorVersion,
          lyrics: state.details ?? (state.present ? { [track.id]: text } : {}),
          waveforms: state.present ? { [track.id]: { peaks: [1, 2] } } : {},
          ...state.snapshotOverride,
        },
        200,
        !state.noHeaders
          ? {
              "X-Caimack-Catalog-Revision":
                state.headerRevision ?? state.catalogRevision,
              "X-Caimack-State-Revision": state.stateRevision,
            }
          : {},
      );
    if (path === "/api/sync/vectors") {
      state.vectorRequests.push(url.searchParams.get("version"));
      const etag =
        state.vectorEtag === undefined ? state.vectorVersion : state.vectorEtag;
      return json(
        { protocol: 1, items: state.vectorItems ?? [] },
        state.vectorStatus ?? 200,
        etag ? { ETag: `"${etag}"` } : {},
      );
    }
    if (path === "/api/sync/actions") {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const batch = JSON.parse(Buffer.concat(chunks));
      if (batch.serverId !== serverId || batch.userId !== user.id)
        return json({ detail: "Wrong binding" }, 409);
      const results = batch.actions.map((action) => {
        if (!state.actions.has(action.id)) {
          state.actions.set(action.id, action);
          if (action.kind === "favorite") state.favorite = action.payload.value;
        }
        return { id: action.id, status: "applied" };
      });
      if (state.loseReceipt) {
        state.loseReceipt = false;
        return response.destroy();
      }
      return json({ results });
    }
    if (path === "/api/sync/tracks/" + track.id + "/audio") {
      if (url.searchParams.get("version") !== file().fileHash)
        return response.writeHead(412).end();
      return bytes(data(), state.audioRequests, "audio/mpeg");
    }
    if (path === "/api/sync/tracks/" + track.id + "/tags")
      return json({
        fileHash: file().fileHash,
        audioVersion: file().audioVersion,
        prefix: Buffer.from(state.tag).toString("base64"),
        suffix: "",
        payloadSize: payload.length,
      });
    if (path === "/api/tracks/" + track.id + "/stream")
      return bytes(state.wave, state.streamRequests, "audio/wav");
    if (path === "/api/tracks/" + track.id + "/lyrics") return json(text);
    if (path === "/api/tracks/" + track.id + "/waveform")
      return json({ peaks: [1, 2] });
    if (path.endsWith("/hls/master.m3u8")) {
      state.masterRequests++;
      const status = state.hlsStatuses.shift();
      if (status)
        return response
          .writeHead(202, { "X-Caimack-HLS-Status": status })
          .end();
      return response
        .writeHead(200, { "content-type": "application/vnd.apple.mpegurl" })
        .end(
          `#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\n${state.hlsPrefix}normal/index.m3u8\n`,
        );
    }
    if (path.endsWith(`/hls/${state.hlsPrefix}normal/index.m3u8`)) {
      return response
        .writeHead(200, { "content-type": "application/vnd.apple.mpegurl" })
        .end(
          '#EXTM3U\n#EXT-X-MAP:URI="media.m4s",BYTERANGE="8@0"\n#EXTINF:4,\nmedia.m4s\n#EXT-X-ENDLIST\n',
        );
    }
    if (path.endsWith(`/hls/${state.hlsPrefix}normal/media.m4s`))
      return bytes(state.wave, state.streamRequests, "audio/mp4");
    if (path === "/api/playback/signals") return response.writeHead(204).end();
    return json({ detail: "Fixture route not found " + path }, 404);
  });
  await new Promise((resolve) => service.listen(0, "127.0.0.1", resolve));
  return {
    state,
    original: data,
    origin: "http://127.0.0.1:" + service.address().port,
    close: () =>
      new Promise((resolve) => {
        service.close(resolve);
        service.closeAllConnections();
      }),
  };
}
