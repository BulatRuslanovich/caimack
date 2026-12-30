// SPDX-License-Identifier: AGPL-3.0-only
import {
  verifyOwner,
  validateState,
  mergeState,
  stateFields,
} from "./revisions.mjs";
import {
  syncAgent,
  interruptedTransfer,
  retryableTransfer,
} from "./server.mjs";
import { JSONParser, TokenType } from "@streamparser/json";
import { randomUUID } from "node:crypto";
import { constants, createReadStream, createWriteStream } from "node:fs";
import {
  copyFile,
  statfs,
  link,
  lstat,
  mkdir,
  realpath,
  rename,
  rm,
  writeFile,
} from "node:fs/promises";
import {
  basename,
  dirname,
  isAbsolute,
  join,
  relative,
  resolve,
  sep,
} from "node:path";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import {
  checkedBody,
  receiveExport,
  download,
  fileHash,
  fileInfo,
  serveFile,
  transfer,
} from "./files.mjs";
import { isTrack } from "./downloads.mjs";
import { digest, uuid } from "./storage.mjs";

const hash = /^[a-f0-9]{64}$/;
const syncFields = [
  "protocol",
  "serverId",
  "user",
  "generatedAt",
  "tracks",
  "files",
  "albums",
  "artists",
  "libraryOrder",
  "savedLibrary",
  "libraryFolders",
  "genres",
  "playlists",
  "playlistTracks",
  "playlistTrackAddedAt",
  "recent",
  "assets",
  "vectorVersion",
  "recommendationsEnabled",
  "feed",
  "settings",
  "mixes",
  "radio",
];
const detailFields = { lyrics: "lyrics", waveforms: "waveform" };
const noSymlinks =
  "The synchronization folder contains a symbolic link or has moved.";

export function safeName(value) {
  let name = String(value ?? "")
    .normalize("NFC")
    .replace(/[<>:"/\\|?*\u0000-\u001f]/g, "_")
    .replace(/^[ .]+|[ .]+$/g, "");
  if (/^(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\.|$)/i.test(name))
    name = "_" + name;
  let result = "";
  for (const character of name) {
    if (Buffer.byteLength(result + character) > 90) break;
    result += character;
  }
  return result.replace(/[ .]+$/g, "") || "_";
}

function withSuffix(name, suffix) {
  const extension = /\.[^./]+$/.exec(basename(name))?.[0] ?? "";
  return (
    (extension ? name.slice(0, -extension.length) : name) + suffix + extension
  );
}

function lrc(lyrics) {
  const pad = (value) => String(Math.floor(value)).padStart(2, "0");
  return (
    (lyrics.lines ?? [])
      .map((line) => {
        const at = Math.max(0, Number(line.at) || 0);
        return (
          "[" +
          pad(at / 60000) +
          ":" +
          pad((at / 1000) % 60) +
          "." +
          pad((at / 10) % 100) +
          "]" +
          String(line.text).replace(/\r?\n/g, " ")
        );
      })
      .join("\n") + "\n"
  );
}

async function inspectPath(path) {
  try {
    return await lstat(path);
  } catch (reason) {
    if (reason.code === "ENOENT") return null;
    throw reason;
  }
}

async function copyExclusive(source, target) {
  try {
    await link(source, target);
  } catch (reason) {
    if (
      !["EPERM", "EXDEV", "EACCES", "ENOSYS", "ENOTSUP", "EOPNOTSUPP"].includes(
        reason.code,
      )
    )
      throw reason;
    await copyFile(source, target, constants.COPYFILE_EXCL);
  }
}

export class Mirror {
  constructor(db, profile, folder, binding) {
    this.db = db;
    this.folder = folder;
    this.binding = binding;
    this.prefix = profile + ":mirror:" + digest(folder + binding) + ":";
    this.name = db.get(this.prefix + "directory");
  }

  get root() {
    return this.name ? join(this.folder, this.name) : null;
  }

  async begin() {
    if ((await realpath(this.folder)) !== this.folder)
      throw new Error(noSymlinks);
    if (!this.name) {
      const base = "Caimack-" + this.binding;
      for (let attempt = 0; attempt < 10; attempt++) {
        const next = attempt ? base + "-" + randomUUID().slice(0, 8) : base;
        try {
          await mkdir(join(this.folder, next));
          this.name = next;
          this.db.set(this.prefix + "directory", next);
          break;
        } catch (reason) {
          if (reason.code !== "EEXIST") throw reason;
        }
      }
      if (!this.name)
        throw new Error("Could not create a managed music folder.");
    }
    await this.path(".caimack/partial/placeholder", true);
    for (const [key, pending] of this.db.entries(this.prefix + "publish:")) {
      const target = await this.path(pending.record.path, true);
      if (
        (await fileInfo(target)) &&
        (await fileHash(target)) === pending.record.hash
      ) {
        this.commit(key, pending.index, pending.record, pending.previous);
      } else {
        this.db.delete(key);
      }
    }
    await this.clean();
  }

  async path(local, create = false) {
    if (!this.root || isAbsolute(local))
      throw new Error("Invalid managed file path.");
    const absolute = resolve(this.root, local);
    const path = relative(this.root, absolute);
    if (
      !path ||
      path === ".." ||
      path.startsWith(".." + sep) ||
      isAbsolute(path)
    ) {
      throw new Error("Invalid managed file path.");
    }
    let parent = this.root;
    const root = await inspectPath(parent);
    if (!root?.isDirectory() || root.isSymbolicLink())
      throw new Error(noSymlinks);
    for (const item of path.split(sep).slice(0, -1)) {
      parent = join(parent, item);
      if (create) {
        await mkdir(parent).catch((reason) => {
          if (reason.code !== "EEXIST") throw reason;
        });
      }
      const stat = await inspectPath(parent);
      if (!stat && !create) return null;
      if (!stat?.isDirectory() || stat.isSymbolicLink())
        throw new Error(noSymlinks);
    }
    return absolute;
  }

  async partial(key) {
    const target = await this.path(
      ".caimack/partial/" + digest(key) + ".part",
      true,
    );
    const stat = await inspectPath(target);
    if (stat && !stat.isFile()) throw new Error(noSymlinks);
    return target;
  }

  item(index) {
    return this.db.get(this.prefix + "file:" + index);
  }

  items() {
    return this.db
      .entries(this.prefix + "file:")
      .map(([key, record]) => [
        key.slice((this.prefix + "file:").length),
        record,
      ]);
  }

  audioIndex() {
    if (!this.audio) {
      const files = new Map();
      let size = 0;
      const prefix = this.prefix + "file:audio:";
      for (const [key, { hash, size: bytes }] of this.db.entries(prefix)) {
        files.set(key.slice(prefix.length), { hash, size: bytes });
        size += bytes;
      }
      this.audio = { files, size, revision: randomUUID() };
    }
    return this.audio;
  }

  updateAudio(index, record) {
    if (!this.audio || !index.startsWith("audio:")) return;
    const id = index.slice(6);
    const previous = this.audio.files.get(id);
    if (previous?.hash === record?.hash && previous?.size === record?.size)
      return;
    this.audio.size += (record?.size ?? 0) - (previous?.size ?? 0);
    if (record)
      this.audio.files.set(id, { hash: record.hash, size: record.size });
    else this.audio.files.delete(id);
    this.audio.revision = randomUUID();
  }

  async existing(record) {
    if (!record) return null;
    const path = await this.path(record.path);
    const stat = path && (await fileInfo(path));
    return stat ? { path, stat } : null;
  }

  async publish(index, desired, partial, metadata, signal) {
    signal?.throwIfAborted();
    const previous = this.item(index);
    const hash = metadata.hash ?? (await fileHash(partial, signal));
    const oldFile = await this.existing(previous);
    if (
      previous?.hash === hash &&
      previous.desired === desired &&
      oldFile?.stat.size === metadata.size &&
      (await fileHash(oldFile.path, signal)) === hash
    ) {
      const record = {
        ...previous,
        ...metadata,
        hash,
        mtimeMs: oldFile.stat.mtimeMs,
      };
      this.db.set(this.prefix + "file:" + index, record);
      this.updateAudio(index, record);
      await rm(partial, { force: true });
      return record;
    }
    let local = desired;
    let target = await this.path(local, true);
    const previousOwns =
      previous &&
      target === oldFile?.path &&
      (await fileHash(target, signal)) === previous.hash;
    if (!previousOwns && (await inspectPath(target))) {
      do {
        local = withSuffix(desired, " [" + randomUUID().slice(0, 8) + "]");
        target = await this.path(local, true);
      } while (await inspectPath(target));
    }
    signal?.throwIfAborted();
    const record = { ...metadata, path: local, desired, hash };
    const journal = this.prefix + "publish:" + index;
    this.db.set(journal, { record, index, previous });
    if (previousOwns) await rename(partial, target);
    else await copyExclusive(partial, target);
    record.mtimeMs = (await fileInfo(target)).mtimeMs;
    this.commit(journal, index, record, previous);
    await rm(partial, { force: true });
    return record;
  }

  commit(journal, index, record, previous) {
    this.db.transaction(() => {
      this.db.set(this.prefix + "file:" + index, record);
      this.db.delete(journal);
      if (previous && previous.path !== record.path) this.queueDelete(previous);
    });
    this.updateAudio(index, record);
  }

  queueDelete(record) {
    this.db.set(this.prefix + "delete:" + digest(record.path), record);
  }

  retire(index) {
    const record = this.item(index);
    if (!record) return;
    this.db.transaction(() => {
      this.db.delete(this.prefix + "file:" + index);
      this.queueDelete(record);
    });
    this.updateAudio(index, null);
  }

  async clean(signal) {
    for (const [key, record] of this.db.entries(this.prefix + "delete:")) {
      signal?.throwIfAborted();
      const existing = await this.existing(record);
      if (
        existing &&
        existing.stat.size === record.size &&
        (await fileHash(existing.path, signal)) === record.hash
      ) {
        await rm(existing.path, { force: true });
      }
      this.db.delete(key);
    }
  }

  async text(index, name, text, signal, repair) {
    const previous = this.item(index);
    const existing = await this.existing(previous);
    if (
      previous?.desired === name &&
      previous.hash === digest(text) &&
      existing?.stat.size === previous.size &&
      ((!repair && existing.stat.mtimeMs === previous.mtimeMs) ||
        (await fileHash(existing.path, signal)) === previous.hash)
    )
      return previous;
    const partial = await this.partial(index);
    await writeFile(partial, text, { mode: 0o600 });
    return this.publish(
      index,
      name,
      partial,
      { size: Buffer.byteLength(text), hash: digest(text) },
      signal,
    );
  }
}

function validate(snapshot, user, binding) {
  const { protocol, serverId, tracks, files, assets, vectorVersion } = snapshot;
  if (
    protocol !== 1 ||
    !uuid.test(serverId ?? "") ||
    snapshot.user?.id !== user.id ||
    (binding && binding !== serverId) ||
    !Array.isArray(tracks) ||
    !Array.isArray(files) ||
    !Array.isArray(assets) ||
    !Array.isArray(snapshot.albums) ||
    !Array.isArray(snapshot.artists) ||
    !Array.isArray(snapshot.playlists) ||
    !Array.isArray(snapshot.savedLibrary) ||
    typeof snapshot.playlistTracks !== "object" ||
    snapshot.playlistTracks === null ||
    typeof snapshot.generatedAt !== "string" ||
    !hash.test(vectorVersion ?? "")
  ) {
    throw new Error(
      "The server returned an incomplete or different library snapshot.",
    );
  }
  const seen = new Set();
  const versions = new Map(
    tracks.filter(isTrack).map((track) => [track.id, track.mediaVersion]),
  );
  if (
    versions.size !== tracks.length ||
    files.length !== tracks.length ||
    files.some((file) => {
      if (
        !file ||
        seen.has(file.id) ||
        !versions.has(file.id) ||
        !hash.test(file.fileHash ?? "") ||
        (versions.get(file.id) != null &&
          versions.get(file.id) !== file.fileHash) ||
        !/^(?:opaque:)?[a-f0-9]{64}$/.test(file.audioVersion ?? "") ||
        !Number.isSafeInteger(file.size) ||
        file.size < 1 ||
        !["mp3", "flac"].includes(file.extension)
      )
        return true;
      seen.add(file.id);
      return false;
    })
  )
    throw new Error("The library file manifest is incomplete or invalid.");
  return snapshot;
}

export async function parseSnapshot(
  path,
  catalog,
  user,
  signal,
  stateOnly = false,
) {
  const revision = randomUUID();
  const prefix = catalog.detailPrefix(revision);
  const fields = stateOnly ? stateFields : syncFields;
  const snapshot = stateOnly ? {} : { detailsRevision: revision };
  const parser = new JSONParser({
    paths: [
      ...fields.map((key) => "$." + key),
      ...(stateOnly ? [] : ["$.lyrics.*", "$.waveforms.*"]),
    ],
    keepStack: false,
    stringBufferSize: 65536,
  });
  let depth = 0,
    key,
    expectingKey = false;
  const sections = new Set();
  parser.onToken = ({ token, value }) => {
    if (depth === 1 && expectingKey && token === TokenType.STRING) {
      key = value;
      if (sections.has(key)) throw new Error("Duplicate export section.");
      sections.add(key);
      expectingKey = false;
    } else if (depth === 1 && token === TokenType.COMMA) {
      expectingKey = true;
      key = null;
    } else if (
      depth === 1 &&
      Object.hasOwn(detailFields, key) &&
      token !== TokenType.COLON &&
      token !== TokenType.LEFT_BRACE &&
      token !== TokenType.RIGHT_BRACE
    )
      throw new Error("Invalid detail section.");
    if (token === TokenType.LEFT_BRACE || token === TokenType.LEFT_BRACKET) {
      if (depth === 0) expectingKey = true;
      depth++;
    }
    if (token === TokenType.RIGHT_BRACE || token === TokenType.RIGHT_BRACKET)
      depth--;
  };
  const references = new Map();
  let details = [];
  const flush = () => {
    if (!details.length) return;
    catalog.db.transaction(() => {
      for (const [key, value] of details) catalog.db.set(key, value);
    });
    details = [];
  };
  parser.onValue = ({ key, value, stack }) => {
    if (stack.length === 1 && fields.includes(key)) {
      if (Object.hasOwn(snapshot, key))
        throw new Error("Duplicate library snapshot field.");
      snapshot[key] = value;
    }
    const category =
      !stateOnly && stack.length === 2 && detailFields[stack[1].key];
    if (category) {
      const field = category + ":" + key;
      if (
        !uuid.test(key) ||
        references.has(field) ||
        !value ||
        typeof value !== "object" ||
        Array.isArray(value) ||
        (value.trackId != null && value.trackId !== key)
      )
        throw new Error("Invalid or duplicate track detail.");
      references.set(field, key);
      details.push([prefix + field, value]);
      if (details.length >= 16) flush();
    }
  };
  try {
    for await (const chunk of createReadStream(path, { signal }))
      parser.write(chunk);
    if (!parser.isEnded) parser.end();
    flush();
    if (stateOnly) return snapshot;
    if (!sections.has("lyrics") || !sections.has("waveforms"))
      throw new Error("Incomplete detail sections.");
    validate(snapshot, user, catalog.binding);
    const ids = new Set(snapshot.tracks.map((track) => track.id));
    if ([...references.values()].some((id) => !ids.has(id)))
      throw new Error("Track details refer to an unknown track.");
    snapshot.detailCount = references.size;
    return snapshot;
  } catch (reason) {
    catalog.db.deletePrefix(prefix);
    throw reason;
  }
}

export class LibrarySync {
  constructor(
    db,
    scope,
    directory,
    server,
    user,
    catalog,
    assets,
    coverToJpeg,
    downloads,
  ) {
    this.downloads = downloads;
    this.db = db;
    this.scope = scope;
    this.directory = directory;
    this.server = server;
    this.user = user;
    this.catalog = catalog;
    this.assets = assets;
    this.coverToJpeg = coverToJpeg;
    const retry = db.get(scope + ":sync-retry", {});
    this.failures = retry.failures ?? 0;
    this.retryAt = retry.retryAt ?? 0;
    this.config = {
      remote: false,
      manual: false,
      confirmed: false,
      checkedAt: null,
      unfinished: 0,
      ...db.get(scope + ":sync", {
        folder: null,
        enabled: false,
        paused: false,
        lastAt: null,
      }),
    };
    this.progress = {
      completed: 0,
      total: 0,
      bytes: 0,
      trackBytes: 0,
      error: null,
    };
    this.controller = null;
    this.work = null;
    this.actionTimer = null;
    this.lastAttempt = 0;
    this.mirror = this.mirrorFor(catalog.snapshot);
  }

  mirrorFor(snapshot) {
    if (!snapshot || !this.config.folder) return null;
    const identity =
      snapshot.serverId.slice(0, 8) + "-" + this.user.id.slice(0, 8);
    if (
      this.mirror?.binding === identity &&
      this.mirror.folder === this.config.folder
    )
      return this.mirror;
    return new Mirror(this.db, this.scope, this.config.folder, identity);
  }

  configure(changes) {
    if (
      Object.hasOwn(changes, "folder") &&
      this.config.folder !== changes.folder
    ) {
      if (this.catalog.pendingCount)
        throw new Error(
          "Synchronize pending changes before switching folders.",
        );
      if (this.work)
        throw new Error("Pause synchronization before switching folders.");
    }
    if (changes.enabled && !this.config.folder)
      throw new Error("Choose a music folder first.");
    if (changes.remote && !this.server.settings.server.startsWith("https://"))
      throw new Error("Configure an HTTPS server first.");
    if (Object.hasOwn(changes, "folder")) {
      changes.confirmed = false;
      changes.lastAt = null;
      this.sweptAt = 0;
    }
    if (
      ["remote", "manual", "enabled", "folder"].some(
        (key) => key in changes && changes[key] !== this.config[key],
      ) ||
      changes.paused
    ) {
      clearTimeout(this.actionTimer);
      this.actionTimer = null;
      this.controller?.abort();
    }
    Object.assign(this.config, changes);
    this.db.set(this.scope + ":sync", this.config);
    if (Object.hasOwn(changes, "folder"))
      this.mirror = this.mirrorFor(this.catalog.snapshot);
    if (!this.config.enabled || this.config.paused) this.controller?.abort();
  }

  save() {
    this.db.set(this.scope + ":sync", this.config);
  }

  status() {
    return {
      ...this.config,
      ...this.progress,
      phase: this.progress.confirmation
        ? "confirm"
        : this.config.paused
          ? "paused"
          : (this.progress.phase ?? (this.config.lastAt ? "ready" : "waiting")),
      running: !!this.work,
      size: this.mirror?.audioIndex().size ?? 0,
      pending: this.catalog.pendingCount,
      rejected: this.catalog.rejections(),
    };
  }

  async localAudio(id, version) {
    const mirror = this.mirror;
    const entry = mirror?.audioIndex().files.get(id);
    if (!entry || (version && entry.hash !== version)) return null;
    const index = "audio:" + id;
    const record = mirror.item(index);
    const file = await mirror.existing(record).catch(() => null);
    const intact =
      file &&
      file.stat.size === record.size &&
      (file.stat.mtimeMs === record.mtimeMs ||
        (await fileHash(file.path).catch(() => null)) === record.hash);
    if (mirror !== this.mirror || mirror.audioIndex().files.get(id) !== entry)
      return null;
    if (intact) return { path: file.path, record };
    // Preserve ownership metadata for repair and safe cleanup of edited files.
    mirror.updateAudio(index, null);
    this.sweptAt = 0;
    return null;
  }

  async serve(request, path, version) {
    const id = /^\/api\/tracks\/([a-f0-9-]+)\/stream$/i.exec(path)?.[1];
    if (!id) return null;
    const file = await this.localAudio(id, version);
    if (!file) return null;
    const { contentType, hash, size } = file.record;
    return serveFile(request, file.path, contentType, '"' + hash + '"', size);
  }

  automatic() {
    return (
      this.config.enabled &&
      !this.config.paused &&
      !(this.config.remote && this.config.manual)
    );
  }

  schedule(delay = 1500) {
    if (!this.automatic() || this.actionTimer || this.work) return;
    this.actionTimer = setTimeout(
      () => {
        this.actionTimer = null;
        if (this.retryAt > Date.now()) this.schedule(0);
        else if (this.automatic()) this.start(false, true);
      },
      Math.min(2_147_483_647, Math.max(delay, this.retryAt - Date.now())),
    );
    this.actionTimer.unref();
  }

  start(repair = false, automatic = false) {
    if (
      (automatic && (!this.automatic() || this.retryAt > Date.now())) ||
      !this.config.enabled ||
      this.config.paused ||
      !this.config.folder ||
      this.work
    )
      return;
    clearTimeout(this.actionTimer);
    this.actionTimer = null;
    this.controller = new AbortController();
    const signal = this.controller.signal;
    this.policy = Object.freeze({
      server: this.server.settings.server,
      generation: this.server.generation,
      agent: syncAgent(this.server.settings.server),
      userId: this.user.id,
      remote: !!this.config.remote,
    });
    this.progress = {
      phase: "checking",
      completed: 0,
      total: 0,
      bytes: 0,
      trackBytes: 0,
      error: null,
      wire: 0,
      decoded: 0,
      confirmation: null,
    };
    this.lastAttempt = Date.now();
    let next;
    this.work = this.run(signal, repair, automatic)
      .then(() => {
        if (signal.aborted) return;
        if (this.retryAt) {
          this.db.delete(this.scope + ":sync-retry");
          this.failures = this.retryAt = 0;
        }
        if (this.catalog.pendingCount) next = 1500;
      })
      .catch((reason) => {
        if (signal.aborted) return;
        const status = reason.status;
        this.progress.error = reason.message;
        this.progress.phase = [401, 403].includes(status)
          ? "login"
          : interruptedTransfer(reason)
            ? "waiting"
            : "error";
        if (retryableTransfer(reason)) {
          const backoff = Math.min(
            900000,
            5000 * 2 ** Math.min(this.failures++, 8),
          );
          next = Math.max(
            reason.retryMs ?? 0,
            backoff * (0.75 + Math.random() / 2),
          );
          this.retryAt = Date.now() + next;
          this.db.set(this.scope + ":sync-retry", {
            failures: this.failures,
            retryAt: this.retryAt,
          });
        }
      })
      .finally(() => {
        this.policy.agent.destroy();
        this.controller = null;
        this.work = null;
        if (next !== undefined) this.schedule(next);
      });
  }

  async close() {
    clearTimeout(this.actionTimer);
    this.actionTimer = null;
    this.controller?.abort();
    await this.work;
  }

  async statusCheck(signal) {
    const options = { signal, sync: this.policy };
    const response = await this.server.request("/api/sync/status", options);
    await checkedBody(response);
    return verifyOwner(await response.json(), this.user, this.catalog.binding);
  }

  async uploadActions(pending, owner, signal) {
    for (let index = 0; index < pending.length; index += 100) {
      signal.throwIfAborted();
      const group = pending.slice(index, index + 100);
      const { results } = await this.server.json("/api/sync/actions", {
        method: "POST",
        sync: this.policy,
        signal,
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          serverId: owner.serverId,
          userId: this.user.id,
          actions: group,
        }),
      });
      signal.throwIfAborted();
      const ids = new Set(group.map((item) => item.id));
      if (
        !Array.isArray(results) ||
        results.length !== ids.size ||
        results.some(
          (item) =>
            !ids.delete(item?.id) ||
            !["applied", "rejected"].includes(item.status),
        )
      )
        throw new Error("Invalid synchronization receipts.");
      this.catalog.acknowledge(
        results.filter((r) => r.status === "applied").map((r) => r.id),
      );
      for (const result of results)
        if (result.status === "rejected") this.catalog.reject(result);
    }
  }

  async run(signal, repair, automatic) {
    await mkdir(this.directory, { recursive: true, mode: 0o700 });
    const pending = this.catalog.outbox();
    for (let attempt = 0; attempt < 2; attempt++) {
      try {
        this.progress.phase = "checking";
        let status = await this.statusCheck(signal);
        const confirmed = new Set(this.catalog.acknowledged());
        const remaining = new Set(this.catalog.outbox().map((item) => item.id));
        const sending = pending.filter(
          (item) => remaining.has(item.id) && !confirmed.has(item.id),
        );
        if (sending.length) {
          if (!this.catalog.binding)
            throw new Error(
              "Verify the library binding before uploading changes.",
            );
          this.progress.phase = "sending";
          await this.uploadActions(sending, status, signal);
          const after = await this.statusCheck(signal);
          if (after.serverId !== status.serverId)
            throw new Error("The server changed.");
          status = after;
        }
        await this.update(status, signal, repair, automatic);
        return;
      } catch (reason) {
        if (attempt || ![409, 412].includes(reason.status)) throw reason;
      }
    }
  }

  async update(status, signal, repair, automatic) {
    const old = this.catalog.snapshot;
    const acknowledged = this.catalog.acknowledged();
    let full =
      repair ||
      !old?.catalogRevision ||
      !old?.stateRevision ||
      old.catalogRevision !== status.catalogRevision;
    if (!full) {
      try {
        validate(old, this.user, status.serverId);
        validateState(old, old);
        if (
          !old.detailsRevision ||
          old.detailCount !==
            this.db.count(this.catalog.detailPrefix(old.detailsRevision))
        )
          full = true;
      } catch {
        full = true;
      }
    }
    const change =
      full ||
      acknowledged.length > 0 ||
      old.stateRevision !== status.stateRevision;
    let snapshot = old;
    const stage = join(this.directory, "snapshot.part");
    let staged;
    try {
      if (change) {
        const path = full
          ? "/api/sync/snapshot"
          : "/api/sync/state?catalogRevision=" +
            encodeURIComponent(old.catalogRevision);
        const response = await this.server.request(path, {
          signal,
          sync: this.policy,
        });
        const traffic = await receiveExport(response, stage, signal);
        this.progress.wire += traffic.wire;
        this.progress.decoded += traffic.decoded;
        staged = await parseSnapshot(
          stage,
          this.catalog,
          this.user,
          signal,
          !full,
        );
        if (full) {
          snapshot = staged;
          if (snapshot.serverId !== status.serverId)
            throw new Error("The library owner changed.");
          snapshot.catalogRevision = response.headers.get(
            "x-caimack-catalog-revision",
          );
          snapshot.stateRevision = response.headers.get(
            "x-caimack-state-revision",
          );
          verifyOwner(
            { ...snapshot, statusVersion: 1, userId: snapshot.user.id },
            this.user,
            status.serverId,
          );
          validateState(snapshot, snapshot);
        } else snapshot = mergeState(old, staged, this.user);
      }
      signal.throwIfAborted();
      const mirror = this.mirrorFor(snapshot);
      await mirror.begin();
      this.progress.total = snapshot.files.length;
      this.progress.trackBytes = snapshot.files.reduce((n, f) => n + f.size, 0);
      if (this.policy.remote && !this.config.confirmed) {
        const estimate = await this.estimate(mirror, snapshot, signal);
        if (estimate.count && !(await this.confirm(estimate, signal))) return;
      }
      signal.throwIfAborted();
      this.mirror = mirror;
      if (change) {
        // The SQLite snapshot is authoritative. The managed JSON is a
        // recoverable derived file, including for a state-only update.
        this.catalog.accept(
          snapshot,
          acknowledged,
          full ? mirror.prefix + "prune" : null,
        );
        this.config.accepted = JSON.stringify([
          snapshot.detailsRevision,
          snapshot.stateRevision,
        ]);
        this.config.unfinished =
          snapshot.files.length + snapshot.assets.length + 1;
        this.save();
      }
      const previous = mirror.item("catalog");
      const version = JSON.stringify([
        snapshot.detailsRevision,
        snapshot.stateRevision,
      ]);
      const exported = await mirror.existing(previous);
      const rewrite =
        change ||
        previous?.version !== version ||
        !exported ||
        exported.stat.size !== previous.size ||
        (repair && (await fileHash(exported.path, signal)) !== previous.hash);
      if (rewrite) {
        const target = await mirror.partial("catalog");
        if (full) await copyFile(stage, target);
        else await this.writeCatalog(snapshot, target, signal);
        await mirror.publish(
          "catalog",
          ".caimack/library.json",
          target,
          { version, size: (await fileInfo(target)).size },
          signal,
        );
      }
      this.config.checkedAt = new Date().toISOString();
      this.save();
      const sweep =
        rewrite ||
        !automatic ||
        !this.config.lastAt ||
        this.config.unfinished ||
        !this.sweptAt ||
        Date.now() - this.sweptAt >= 3600000;
      if (sweep) {
        await this.reconcile(mirror, snapshot, signal, repair, full);
        this.sweptAt = Date.now();
      }
      if (!this.config.unfinished) {
        this.progress.completed = this.progress.total;
        this.progress.bytes = this.progress.trackBytes;
      }
      this.progress.phase = this.config.unfinished ? "waiting" : "ready";
    } finally {
      if (
        full &&
        staged?.detailsRevision &&
        this.catalog.snapshot?.detailsRevision !== staged.detailsRevision
      )
        this.db.deletePrefix(this.catalog.detailPrefix(staged.detailsRevision));
      await rm(stage, { force: true });
    }
  }

  async writeCatalog(snapshot, target, signal) {
    const catalog = this.catalog;
    async function* parts() {
      yield "{";
      for (const field of syncFields) {
        if (snapshot[field] === undefined) continue;
        yield JSON.stringify(field) +
          ":" +
          JSON.stringify(snapshot[field]) +
          ",";
      }
      for (const [field, category] of Object.entries(detailFields)) {
        yield JSON.stringify(field) + ":{";
        let first = true;
        for (const track of snapshot.tracks) {
          signal.throwIfAborted();
          const item = catalog.detail(
            snapshot.detailsRevision,
            category,
            track.id,
          );
          if (!item) continue;
          yield (first ? "" : ",") +
            JSON.stringify(track.id) +
            ":" +
            JSON.stringify(item);
          first = false;
        }
        yield field === "lyrics" ? "}," : "}";
      }
      yield "}";
    }
    await pipeline(
      Readable.from(parts()),
      createWriteStream(target, { mode: 0o600 }),
      { signal },
    );
  }

  async estimate(mirror, snapshot, signal) {
    let count = 0,
      bytes = 0;
    for (const file of snapshot.files) {
      signal.throwIfAborted();
      const index = "audio:" + file.id;
      const item = mirror.item(index);
      const saved = await mirror.existing(item);
      if (
        saved &&
        item.hash === file.fileHash &&
        saved.stat.size === file.size &&
        (saved.stat.mtimeMs === item.mtimeMs ||
          (await fileHash(saved.path, signal)) === file.fileHash)
      )
        continue;
      const path = await mirror.partial(index + ":" + file.fileHash);
      const partial = await fileInfo(path);
      if (
        partial?.size === file.size &&
        (await fileHash(path, signal)) === file.fileHash
      )
        continue;
      if (await this.downloads?.original(file, signal)) continue;
      count++;
      bytes +=
        file.size -
        ((partial?.size ?? 0) < file.size ? (partial?.size ?? 0) : 0);
    }
    const space = await statfs(mirror.folder);
    return { count, bytes, free: space.bavail * space.bsize };
  }

  confirm(estimate, signal) {
    signal.throwIfAborted();
    this.progress.phase = "confirm";
    this.progress.confirmation = estimate;
    // A restart while this prompt is open must not grant permission.
    this.config.paused = true;
    this.save();
    return new Promise((resolve) => {
      const cancel = () => finish(false);
      const finish = (accepted) => {
        signal.removeEventListener("abort", cancel);
        this.answer = null;
        this.progress.confirmation = null;
        if (accepted) {
          this.config.confirmed = true;
          this.config.paused = false;
          this.save();
        }
        resolve(accepted);
      };
      this.answer = finish;
      signal.addEventListener("abort", cancel, { once: true });
    });
  }

  async reconcile(mirror, snapshot, signal, repair, full) {
    this.progress.phase = "files";
    this.progress.bytes = this.progress.completed = 0;
    this.config.unfinished = snapshot.files.length + snapshot.assets.length + 1;
    this.save();
    const previous = mirror.item("vectors");
    const present = await mirror.existing(previous);
    let changed = full;
    if (
      previous?.version !== snapshot.vectorVersion ||
      !present ||
      present.stat.size !== previous.size ||
      (repair && (await fileHash(present.path, signal)) !== previous.hash)
    ) {
      await this.vectors(mirror, snapshot.vectorVersion, signal);
      changed = true;
    }
    this.config.unfinished--;
    const versions = new Map();
    for (const asset of snapshot.assets) {
      signal.throwIfAborted();
      const path = "/" + asset.path;
      versions.set(path, asset.version);
      const prior = this.assets.record(path);
      if (
        prior?.version !== asset.version ||
        !(await fileInfo(join(this.assets.directory, prior.file)))
      ) {
        await this.assets.save(path, {
          version: asset.version,
          signal,
          sync: this.policy,
        });
        if (this.assets.record(path)?.version !== asset.version)
          throw new Error("Artwork was not saved.");
        changed = true;
      }
      this.config.unfinished--;
    }
    const tracks = new Map(snapshot.tracks.map((track) => [track.id, track]));
    for (const file of snapshot.files) {
      signal.throwIfAborted();
      const track = tracks.get(file.id);
      const before = mirror.item("audio:" + file.id);
      const done = this.progress.bytes;
      const record = await this.audio(
        mirror,
        file,
        track,
        signal,
        repair,
        before,
      );
      this.progress.bytes = done + file.size;
      if (record !== before) changed = true;
      await this.companions(
        mirror,
        snapshot,
        track,
        record,
        signal,
        versions,
        repair,
      );
      this.progress.completed++;
      this.config.unfinished--;
    }
    await this.playlists(mirror, snapshot, signal, repair);
    // Only the accepted full manifest authorizes pruning. Persist this
    // permission across a crash while fetching replacement files.
    if (this.db.get(mirror.prefix + "prune") === snapshot.detailsRevision) {
      for (const [key] of mirror.items()) {
        signal.throwIfAborted();
        if (
          /^(?:audio|lyrics|cover):/.test(key) &&
          !tracks.has(key.split(":")[1])
        )
          mirror.retire(key);
      }
      this.db.delete(mirror.prefix + "prune");
    }
    await mirror.clean(signal);
    signal.throwIfAborted();
    this.config.unfinished = 0;
    if (
      changed ||
      !this.config.lastAt ||
      this.config.applied !== this.config.accepted
    ) {
      this.config.lastAt = new Date().toISOString();
      this.config.applied = this.config.accepted;
    }
    this.save();
  }

  async vectors(mirror, version, signal) {
    const response = await this.server.request(
      "/api/sync/vectors?version=" + version,
      {
        signal,
        sync: this.policy,
      },
    );
    // Leave the previous file intact and retry with the next snapshot.
    if (
      response.status === 412 ||
      (response.ok &&
        (response.status !== 200 ||
          response.headers.get("etag") !== `"${version}"`))
    ) {
      await response.body?.cancel();
      throw Object.assign(
        new Error("Vector revision changed. Retry synchronization."),
        { status: 412 },
      );
    }
    const partial = await mirror.partial("vectors");
    const size = await transfer(response, partial, { signal });
    await mirror.publish(
      "vectors",
      ".caimack/vectors.json",
      partial,
      { size, version },
      signal,
    );
  }

  async audio(mirror, file, track, signal, repair, previous) {
    const { id, size, fileHash: expected, audioVersion, extension } = file;
    const index = "audio:" + id;
    const desired = join(
      safeName(track.artistName),
      safeName(track.albumTitle || "Singles"),
      safeName(track.title) + " [" + id.slice(0, 8) + "]." + extension,
    );
    const existing = await mirror.existing(previous);
    if (
      existing &&
      previous.hash === expected &&
      previous.desired === desired &&
      existing.stat.size === size &&
      existing.stat.mtimeMs === previous.mtimeMs &&
      (!repair || (await fileHash(existing.path, signal)) === expected)
    ) {
      mirror.updateAudio(index, previous);
      return previous;
    }
    const partKey = index + ":" + expected;
    const pending = mirror.prefix + "partial:" + index;
    const prior = this.db.get(pending);
    if (prior && prior !== partKey) {
      const abandoned = await mirror.partial(prior);
      await rm(abandoned, { force: true });
    }
    this.db.set(pending, partKey);
    const target = await mirror.partial(partKey);
    const root = "/api/sync/tracks/" + id;
    const done = this.progress.bytes;
    let tags = null;
    let patched = false;
    let contentType =
      previous?.contentType ??
      (extension === "flac" ? "audio/flac" : "audio/mpeg");
    if (
      existing &&
      previous.hash === expected &&
      (await fileHash(existing.path, signal)) === expected
    ) {
      await copyFile(existing.path, target);
      patched = (await fileHash(target, signal)) === expected;
      if (!patched) await rm(target, { force: true });
    } else if (
      existing &&
      previous.audioVersion === audioVersion &&
      previous.hash !== expected &&
      previous.payloadSize > 0 &&
      !audioVersion.startsWith("opaque:")
    ) {
      tags = await this.tags(root, expected, audioVersion, size, signal);
      if (previous.payloadSize === tags.payloadSize) {
        const range = {
          start: previous.prefix,
          end: previous.prefix + previous.payloadSize - 1,
          signal,
        };
        const bytes = async function* () {
          yield tags.head;
          yield* createReadStream(existing.path, range);
          yield tags.tail;
        };
        await pipeline(
          Readable.from(bytes()),
          createWriteStream(target, { mode: 0o600 }),
          { signal },
        );
        patched = (await fileHash(target, signal)) === expected;
        if (!patched) await rm(target, { force: true });
      }
    }
    if (!patched) {
      const original = await this.downloads?.original(file, signal);
      if (original) {
        // Exports are editable. A hard link would let edits corrupt the private download.
        await copyFile(original.path, target, constants.COPYFILE_FICLONE);
        patched = (await fileHash(target, signal)) === expected;
        if (patched) contentType = original.contentType ?? contentType;
        else await rm(target, { force: true });
      }
    }
    for (let attempt = 0; !patched; attempt++) {
      const result = await download(
        (headers) =>
          this.server.request(root + "/audio?version=" + expected, {
            signal,
            sync: this.policy,
            headers,
          }),
        target,
        {
          etag: '"' + expected + '"',
          total: size,
          exact: true,
          signal,
          onHeaders: (_etag, _size, type) => {
            if (type?.startsWith("audio/") || type === "video/mp4")
              contentType = type;
          },
          onProgress: (bytes) => {
            this.progress.bytes = done + bytes;
          },
        },
      );
      if ((await fileHash(target, signal)) === expected) break;
      await rm(target, { force: true });
      // Only a damaged prefix warrants one clean transfer.
      if (!result.resumed || attempt > 0)
        throw new Error("Checksum failed for " + track.title);
    }
    tags ??= await this.tags(root, expected, audioVersion, size, signal);
    const record = await mirror.publish(
      index,
      desired,
      target,
      {
        size,
        hash: expected,
        audioVersion,
        payloadSize: tags.payloadSize,
        prefix: tags.head.length,
        contentType,
      },
      signal,
    );
    this.db.delete(pending);
    return record;
  }

  async tags(path, expected, audioVersion, size, signal) {
    const result = await this.server.json(path + "/tags?version=" + expected, {
      sync: this.policy,
      signal,
    });
    const head = Buffer.from(result.prefix, "base64");
    const tail = Buffer.from(result.suffix, "base64");
    if (
      result.fileHash !== expected ||
      result.audioVersion !== audioVersion ||
      !Number.isSafeInteger(result.payloadSize) ||
      result.payloadSize < 1 ||
      head.length + tail.length + result.payloadSize !== size
    ) {
      throw new Error(
        "The server audio metadata changed during synchronization.",
      );
    }
    return { head, tail, payloadSize: result.payloadSize };
  }

  async companions(mirror, snapshot, track, record, signal, versions, repair) {
    const key = track.id;
    const base = record.path.replace(/\.[^.]+$/, "");
    const lyrics = this.catalog.detail(snapshot.detailsRevision, "lyrics", key);
    if (lyrics?.lines?.length || lyrics?.plain) {
      const timed = !!lyrics.lines?.length;
      await mirror.text(
        "lyrics:" + key,
        base + (timed ? ".lrc" : ".txt"),
        timed ? lrc(lyrics) : lyrics.plain,
        signal,
        repair,
      );
    } else mirror.retire("lyrics:" + key);
    if (!track.hasCover) {
      mirror.retire("cover:" + key);
      return;
    }
    const asset = track.albumId
      ? "/api/albums/" + track.albumId + "/cover"
      : "/api/tracks/" + key + "/cover";
    const version = versions.get(asset) ?? track.mediaVersion ?? record.hash;
    const prior = mirror.item("cover:" + key);
    const local = await mirror.existing(prior);
    if (
      prior?.version === version &&
      prior.desired === base + ".jpg" &&
      local?.stat.size === prior.size &&
      (!repair || (await fileHash(local.path, signal)) === prior.hash)
    )
      return;
    await this.assets.save(asset, { version, signal, sync: this.policy });
    const art = this.assets.record(asset);
    if (!art) throw new Error("Missing artwork.");
    const image = await this.coverToJpeg(join(this.assets.directory, art.file));
    if (!image?.length) throw new Error("Invalid cover image.");
    const partial = await mirror.partial("cover:" + key);
    await writeFile(partial, image, { mode: 0o600 });
    await mirror.publish(
      "cover:" + key,
      base + ".jpg",
      partial,
      { size: image.length, version },
      signal,
    );
  }

  async playlists(mirror, snapshot, signal, repair) {
    const keep = new Set();
    const write = async (key, name, ids) => {
      keep.add(key);
      const rows = ids.flatMap((id) => {
        const file = mirror.item("audio:" + id);
        return file ? [file.path.split(sep).join("/")] : [];
      });
      await mirror.text(
        key,
        name + ".m3u8",
        "#EXTM3U\n" + rows.join("\n") + "\n",
        signal,
        repair,
      );
    };
    for (const list of snapshot.playlists) {
      if (!uuid.test(list.id ?? "")) continue;
      await write(
        "playlist:" + list.id,
        safeName(list.name) + " [" + list.id.slice(0, 8) + "]",
        snapshot.playlistTracks[list.id] ?? [],
      );
    }
    for (const kind of ["daily", "new", "top"]) {
      await write(
        "playlist:" + kind,
        "Caimack " + kind,
        (snapshot.mixes?.[kind]?.tracks ?? []).map((track) => track.id),
      );
    }
    await write(
      "playlist:radio",
      "Caimack Radio",
      (snapshot.radio?.tracks ?? []).map((item) => item.track.id),
    );
    for (const [key] of mirror.items()) {
      if (key.startsWith("playlist:") && !keep.has(key)) mirror.retire(key);
    }
  }
}
