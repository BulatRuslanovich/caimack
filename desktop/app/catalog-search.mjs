// SPDX-License-Identifier: AGPL-3.0-only
// The projection owns the index. Replacing it on a sync or local edit also
// drops the normalized fields, without retaining another account's rows.
const normalized = (s) =>
  String(s ?? "")
    .toLowerCase()
    .trim()
    .replace(/ +/g, " ");
const key = (s) =>
  s
    .replaceAll("ё", "е")
    .replace(/[\s.,():;–—‐‑−\[\]{}-]+/gu, " ")
    .replace(/(^| )(ft|featuring)(?= |$)/g, "$1feat")
    .trim() || s;

function oneEdit(value, term) {
  const delta = value.length - term.length;
  if (Math.abs(delta) > 1) return false;
  let i = 0;
  while (i < term.length && value[i] === term[i]) i++;
  if (delta > 0) return value.slice(i + 1) === term.slice(i);
  if (delta < 0) return value.slice(i) === term.slice(i + 1);
  return (
    value.slice(i + 1) === term.slice(i + 1) ||
    (value[i] === term[i + 1] &&
      value[i + 1] === term[i] &&
      value.slice(i + 2) === term.slice(i + 2))
  );
}

function entry(item, shared) {
  const name = normalized(item.title ?? item.name);
  const fields = [];
  function add(raw) {
    if (!raw) return;
    if (!shared.has(raw)) shared.set(raw, key(normalized(raw)));
    const value = shared.get(raw);
    if (!fields.includes(value)) fields.push(value);
  }
  add(item.artistName);
  add(item.albumTitle);
  add(item.genreName);
  for (const artist of item.artists ?? []) add(artist.name);
  return { item, name, title: key(name), fields };
}

const kinds = {
  artists: "Artist",
  albums: "Album",
  tracks: "Track",
  genres: "Genre",
};

export function filterCatalog(view, query, category) {
  if (!query.trim()) return view.lists[category].slice();
  return searchCatalog(view, query, category, undefined, false);
}

export function searchCatalog(view, query, category, limit, ranked = true) {
  const literal = normalized(query);
  const term = key(literal);
  const fuzzy = /^[\p{L}\p{N}]{5,32}$/u.test(term);
  const matches = (value) =>
    value.includes(term) || (fuzzy && oneEdit(value, term));
  const rank = ({ name, title, fields }) => {
    if (name === literal) return -1;
    if (title === term) return 0;
    if (title.startsWith(term)) return 1;
    if (title.includes(" " + term)) return 2;
    if (title.includes(term)) return 3;
    if (fuzzy && oneEdit(title, term)) return 4;
    return fields.some(matches) ? 5 : Infinity;
  };
  const index = (view.searchIndex ??= new Map());
  const find = (kind) => {
    if (ranked && [...literal].length < 2) return [];
    if (!index.has(kind)) {
      const items =
        kind === "playlists" ? [...view.playlists.values()] : view.lists[kind];
      const shared = new Map();
      index.set(
        kind,
        items.map((item) => entry(item, shared)),
      );
    }
    const hits = [];
    for (const row of index.get(kind)) {
      const score = rank(row);
      if (score !== Infinity) hits.push({ row, score });
    }
    if (!ranked) return hits;
    return hits.sort(
      (a, b) =>
        a.score - b.score ||
        a.row.name.localeCompare(b.row.name) ||
        a.row.item.id.localeCompare(b.row.item.id),
    );
  };
  if (category && Object.hasOwn(kinds, category))
    return find(category).map(({ row }) => row.item);
  const result = {};
  let best = Infinity;
  for (const kind of [...Object.keys(kinds), "playlists"]) {
    const hits = find(kind);
    result[kind] = hits.slice(0, limit).map(({ row }) => row.item);
    if (kind !== "playlists" && hits.length && hits[0].score < best) {
      best = hits[0].score;
      const type = kinds[kind];
      result.top = { kind: type, [type.toLowerCase()]: hits[0].row.item };
    }
  }
  return result;
}
