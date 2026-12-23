// SPDX-License-Identifier: AGPL-3.0-only
import { uuid } from "./storage.mjs";

const object = (value) =>
  value !== null && typeof value === "object" && !Array.isArray(value);
const version = (value) =>
  typeof value === "string" && value.trim().length > 0 && value.length <= 1024;
const stateKeys = [
  "user",
  "settings",
  "recent",
  "savedLibrary",
  "libraryFolders",
  "libraryOrder",
  "playlists",
  "playlistTracks",
  "playlistTrackAddedAt",
  "recommendationsEnabled",
  "mixes",
  "radio",
  "feed",
];

export const stateFields = [
  ...stateKeys,
  "favoriteIds",
  "playlistAssets",
  "statusVersion",
  "serverId",
  "userId",
  "catalogRevision",
  "stateRevision",
];

export function verifyOwner(status, user, binding, legacy = false) {
  if (
    !uuid.test(status?.serverId ?? "") ||
    (binding && binding !== status.serverId) ||
    status.userId !== user.id
  )
    throw new Error("The server or account changed. Check the connection.");
  if (
    !legacy &&
    (status.statusVersion !== 1 ||
      !version(status.catalogRevision) ||
      !version(status.stateRevision))
  )
    throw new Error("Unsupported or incomplete synchronization status.");
  return status;
}

function idsOf(items) {
  if (!Array.isArray(items) || items.some((item) => !uuid.test(item?.id ?? "")))
    throw new Error("Invalid library collection.");
  const ids = new Set(items.map((item) => item.id));
  if (ids.size !== items.length)
    throw new Error("Duplicate library identifier.");
  return ids;
}

export function validateState(state, snapshot, favorites = false) {
  const tracks = idsOf(snapshot.tracks);
  const playlists = idsOf(state.playlists);
  const albums = idsOf(snapshot.albums);
  const artists = idsOf(snapshot.artists);
  const folders = idsOf(state.libraryFolders);
  const entities = new Map([
    ["playlist", playlists],
    ["album", albums],
    ["artist", artists],
  ]);
  const references = (ids) =>
    Array.isArray(ids) && ids.every((id) => tracks.has(id));
  const embedded = (items) =>
    Array.isArray(items) && items.every((item) => tracks.has(item?.id));
  const assets = favorites ? state.playlistAssets : state.assets;
  if (
    !Array.isArray(snapshot.genres) ||
    !object(state.settings) ||
    !object(state.libraryOrder) ||
    !Object.values(state.libraryOrder).every(
      (items) =>
        Array.isArray(items) && items.every((k) => typeof k === "string"),
    ) ||
    !object(state.playlistTracks) ||
    !object(state.playlistTrackAddedAt) ||
    !Array.isArray(state.savedLibrary) ||
    state.savedLibrary.some(
      (item) =>
        !entities.get(item?.kind)?.has(item.id) ||
        (item.folderId != null && !folders.has(item.folderId)),
    ) ||
    state.libraryFolders.some(
      (folder) => folder.parentId != null && !folders.has(folder.parentId),
    ) ||
    !references(state.recent) ||
    (favorites &&
      (!references(state.favoriteIds) ||
        new Set(state.favoriteIds).size !== state.favoriteIds.length)) ||
    !Object.entries(state.playlistTracks).every(
      ([list, ids]) => playlists.has(list) && references(ids),
    ) ||
    !Object.entries(state.playlistTrackAddedAt).every(
      ([list, dates]) =>
        playlists.has(list) &&
        object(dates) &&
        Object.entries(dates).every(
          ([id, date]) => tracks.has(id) && typeof date === "string",
        ),
    ) ||
    state.playlists.some(
      (list) =>
        typeof list.name !== "string" ||
        (list.trackCount ?? 0) !== (state.playlistTracks[list.id]?.length ?? 0),
    ) ||
    typeof state.recommendationsEnabled !== "boolean" ||
    !object(state.mixes) ||
    !Object.values(state.mixes).every((mix) => embedded(mix?.tracks)) ||
    !Array.isArray(state.radio?.tracks) ||
    !embedded(state.radio.tracks.map((item) => item?.track)) ||
    !Array.isArray(state.feed?.blocks) ||
    state.feed.blocks.some(
      (block) =>
        !object(block) ||
        (block.tracks && !embedded(block.tracks)) ||
        (block.playlists &&
          !block.playlists.every((list) => playlists.has(list.id))) ||
        (block.artists &&
          !block.artists.every((artist) => artists.has(artist.id))) ||
        (block.albums && !block.albums.every((album) => albums.has(album.id))),
    ) ||
    !Array.isArray(assets) ||
    new Set(assets.map((asset) => asset?.path)).size !== assets.length ||
    assets.some((asset) => {
      const match =
        /^api\/(albums|playlists|artists)\/([a-f0-9-]+)\/(cover|image)$/i.exec(
          asset?.path,
        );
      return (
        !match ||
        !version(asset.version) ||
        (favorites && match[1] !== "playlists") ||
        !entities.get(match[1].slice(0, -1)).has(match[2]) ||
        (match[1] === "artists") !== (match[3] === "image")
      );
    })
  )
    throw new Error("Invalid or incomplete library state.");
}

export function mergeState(snapshot, state, user) {
  verifyOwner(state, user, snapshot.serverId);
  if (
    state.catalogRevision !== snapshot.catalogRevision ||
    state.user?.id !== user.id
  )
    throw new Error("The library state belongs to another catalog or account.");
  validateState(state, snapshot, true);
  const favorites = new Set(state.favoriteIds);
  return {
    ...snapshot,
    ...Object.fromEntries(stateKeys.map((key) => [key, state[key]])),
    stateRevision: state.stateRevision,
    assets: [
      ...snapshot.assets.filter(
        (asset) => !asset.path.startsWith("api/playlists/"),
      ),
      ...state.playlistAssets,
    ],
    tracks: snapshot.tracks.map((track) => ({
      ...track,
      isFavorite: favorites.has(track.id),
    })),
  };
}
