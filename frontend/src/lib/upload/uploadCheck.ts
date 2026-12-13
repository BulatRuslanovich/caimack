// SPDX-License-Identifier: AGPL-3.0-only

import { api } from "@/lib/api";
import { mapConcurrent } from "./upload";
import { readAudioTags } from "./audioTags";
import type { HashResponse } from "./fileHash.worker";
import type { Track, UploadProbeBasis, UploadProbeFile, UploadProbeVerdict } from "@/lib/types";

export type FileCheck =
  | { state: "checked"; verdict: UploadProbeVerdict; basis: UploadProbeBasis; match: Track | null }
  | { state: "failed" };

const HASH_CONCURRENCY = 2;
const fileHashes = new WeakMap<File, string>();

let hashWorker: Worker | null = null;
let nextHashId = 0;
const pendingHashes = new Map<number, (hash?: string) => void>();

export function fileKey(file: File): string {
  return `${file.name}:${file.size}:${file.lastModified}`;
}

export function isDuplicate(check: FileCheck | undefined): boolean {
  return check?.state === "checked" && check.verdict === "Duplicate";
}

// A retry needs a definite hash miss. Missing metadata, a failed lookup or a
// duplicate without a readable track cannot establish that the upload failed.
export async function findInLibrary(file: File): Promise<Track | null> {
  const contentHash = await sha256Hex(file);
  if (!contentHash) throw new Error("Cannot verify upload without a file hash");
  const { files } = await api.checkUpload([{ fileName: file.name, contentHash }]);
  const check = files[0];
  if (check?.basis === "Hash" && check.fileName === file.name) {
    if (check.verdict === "New") return null;
    if (check.verdict === "Duplicate" && check.match?.id) return check.match;
  }
  throw new Error("Upload verification was inconclusive");
}

export async function checkAgainstLibrary(files: File[]): Promise<Record<string, FileCheck>> {
  const checks: Record<string, FileCheck> = {};

  try {
    const result = await api.checkUpload(await describeAll(files));

    result.files.forEach((entry, index) => {
      const file = files[index];
      if (!file) return;

      checks[fileKey(file)] = {
        state: "checked",
        verdict: entry.verdict,
        basis: entry.basis,
        match: entry.match ?? null,
      };
    });
  } catch {}

  for (const file of files) checks[fileKey(file)] ??= { state: "failed" };

  return checks;
}

function describeAll(files: File[]): Promise<UploadProbeFile[]> {
  return mapConcurrent(files, HASH_CONCURRENCY, describe);
}

async function describe(file: File): Promise<UploadProbeFile> {
  const tags = await readAudioTags(file);

  const [contentHash, durationSeconds] = await Promise.all([
    sha256Hex(file),
    tags.title && tags.artist ? readDuration(file).catch(() => undefined) : undefined,
  ]);

  return {
    fileName: file.name,
    contentHash,
    title: tags.title,
    artist: tags.artist,
    durationSeconds,
  };
}

async function readDuration(file: File): Promise<number | undefined> {
  if (typeof Audio === "undefined") return undefined;
  const audio = new Audio();
  const url = URL.createObjectURL(file);
  try {
    return await new Promise<number | undefined>((resolve) => {
      const timeout = setTimeout(() => resolve(undefined), 3000);
      audio.onloadedmetadata = () => {
        clearTimeout(timeout);
        const seconds = Math.round(audio.duration);
        resolve(Number.isFinite(seconds) && seconds > 0 ? seconds : undefined);
      };
      audio.onerror = () => {
        clearTimeout(timeout);
        resolve(undefined);
      };
      audio.preload = "metadata";
      audio.src = url;
    });
  } finally {
    audio.onloadedmetadata = audio.onerror = null;
    audio.removeAttribute("src");
    URL.revokeObjectURL(url);
  }
}

async function sha256Hex(file: File): Promise<string | undefined> {
  const cached = fileHashes.get(file);
  if (cached) return cached;
  const hash = await computeHash(file);
  if (hash) fileHashes.set(file, hash);
  return hash;
}

async function computeHash(file: File): Promise<string | undefined> {
  try {
    if (typeof Worker === "undefined") {
      const { sha256File } = await import("./fileHash");
      return await sha256File(file);
    }

    const worker = (hashWorker ??= createHashWorker());
    const id = nextHashId++;

    return await new Promise<string | undefined>((resolve) => {
      pendingHashes.set(id, resolve);
      worker.postMessage({ id, file });
    });
  } catch {
    return undefined;
  }
}

function createHashWorker(): Worker {
  const worker = new Worker(new URL("./fileHash.worker.ts", import.meta.url), { type: "module" });

  worker.addEventListener("message", (event: MessageEvent<HashResponse>) => {
    const { id, hash } = event.data;
    const resolve = pendingHashes.get(id);
    if (!resolve) return;

    pendingHashes.delete(id);
    resolve(hash);
  });

  worker.addEventListener("error", () => {
    for (const resolve of pendingHashes.values()) resolve(undefined);
    pendingHashes.clear();
    hashWorker = null;
    worker.terminate();
  });

  return worker;
}
