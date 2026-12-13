// SPDX-License-Identifier: AGPL-3.0-only

import { requestLocale, tr } from "@/lib/i18n";
import { API_BASE, ApiError, GATEWAY_STATUSES, refreshSession } from "@/lib/http";
import type { Track, UploadProgress, UploadResult } from "@/lib/types";

const UPLOAD_CONCURRENCY = 3;

const RETRY_DELAYS_MS = [2_000, 5_000, 15_000];

class TransientUploadError extends ApiError {}

export async function mapConcurrent<T, R>(
  items: T[],
  limit: number,
  run: (item: T, index: number) => Promise<R>,
): Promise<R[]> {
  const results = new Array<R>(items.length);
  let next = 0;

  const worker = async () => {
    while (next < items.length) {
      const index = next++;
      results[index] = await run(items[index], index);
    }
  };

  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, worker));
  return results;
}

export async function uploadFiles(
  files: File[],
  onProgress: (progress: UploadProgress) => void,
  onFileDone: (result: UploadResult) => void,
  findUploaded: (file: File) => Promise<Track | null>,
): Promise<UploadResult> {
  const totalBytes = files.reduce((sum, file) => sum + file.size, 0);
  const loaded = new Array<number>(files.length).fill(0);

  let completed = 0;
  let fatal: unknown = null;
  let lastReported = "";

  const report = () => {
    const sent = loaded.reduce((sum, bytes) => sum + bytes, 0);
    const percent = totalBytes === 0 ? 100 : Math.round((sent / totalBytes) * 100);
    const at = Math.min(completed, Math.max(files.length - 1, 0));
    const key = `${percent}:${at}`;
    if (key === lastReported) return;
    lastReported = key;

    onProgress({
      percent,
      fileIndex: at,
      fileCount: files.length,
      fileName: files[at]?.name ?? "",
    });
  };

  report();

  const results = await mapConcurrent(files, UPLOAD_CONCURRENCY, async (file, index) => {
    if (fatal !== null) return null;

    let outcome: UploadResult;
    try {
      outcome = await uploadWithRetries(
        file,
        (bytes) => {
          loaded[index] = bytes;
          report();
        },
        findUploaded,
      );
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) {
        fatal ??= reason;
        return null;
      }

      outcome = {
        uploaded: [],
        failed: [
          {
            fileName: file.name,
            reason: reason instanceof Error ? reason.message : tr("upload.noConnection"),
          },
        ],
      };
    }

    loaded[index] = file.size;
    completed += 1;
    report();
    onFileDone(outcome);
    return outcome;
  });

  if (fatal !== null) throw fatal;

  const acceptedTrackIds = results.flatMap((result) => result?.acceptedTrackIds ?? []);
  return {
    ...(acceptedTrackIds.length > 0 && { acceptedTrackIds }),
    uploaded: results.flatMap((result) => result?.uploaded ?? []),
    failed: results.flatMap((result) => result?.failed ?? []),
  };
}

async function uploadWithRetries(
  file: File,
  onLoaded: (bytes: number) => void,
  findUploaded: (file: File) => Promise<Track | null>,
): Promise<UploadResult> {
  let uncertain: UploadResult | undefined;
  for (let attempt = 0; ; attempt++) {
    if (uncertain) {
      // A late commit can turn a retry into a conflict. Check once more without resending.
      const conflict = uncertain.failed[0]?.code === "conflict";
      const delay = conflict ? undefined : RETRY_DELAYS_MS[attempt - 1];
      if (delay !== undefined) await new Promise((resolve) => setTimeout(resolve, delay));
      try {
        const stored = await findUploaded(file);
        if (stored) return { uploaded: [stored], failed: [] };
      } catch (error) {
        if (error instanceof ApiError && error.status === 401) throw error;
        // Retry the check, never the upload, until we have a definite miss.
        if (delay === undefined) return uncertain;
        continue;
      }
      if (delay === undefined) return uncertain;
      onLoaded(0);
    }

    try {
      const result = await uploadOneFileSigned(file, onLoaded);
      const code = result.failed[0]?.code;
      if (code !== "outcomeUnknown" && !(uncertain && code === "conflict")) return result;
      uncertain = result;
    } catch (reason) {
      if (!(reason instanceof TransientUploadError)) throw reason;
      uncertain = {
        uploaded: [],
        failed: [{ fileName: file.name, reason: reason.message, code: "outcomeUnknown" }],
      };
    }
  }
}

async function uploadOneFileSigned(
  file: File,
  onLoaded: (bytes: number) => void,
): Promise<UploadResult> {
  try {
    return await uploadOneFile(file, onLoaded);
  } catch (reason) {
    if (!(reason instanceof ApiError) || reason.status !== 401) throw reason;
    if (!(await refreshSession())) throw reason;

    return uploadOneFile(file, onLoaded);
  }
}

function isUploadResult(value: unknown): value is UploadResult {
  if (!value || typeof value !== "object") return false;
  const { uploaded, failed, acceptedTrackIds } = value as Partial<UploadResult>;
  return (
    Array.isArray(uploaded) &&
    uploaded.every((track) => typeof track?.id === "string") &&
    Array.isArray(failed) &&
    failed.every((item) => typeof item?.reason === "string" && typeof item.fileName === "string") &&
    (acceptedTrackIds === undefined ||
      (Array.isArray(acceptedTrackIds) &&
        acceptedTrackIds.every((id) => typeof id === "string" && id.length > 0))) &&
    uploaded.length + failed.length + (acceptedTrackIds?.length ?? 0) === 1
  );
}

function uploadOneFile(file: File, onLoaded: (bytes: number) => void): Promise<UploadResult> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", `${API_BASE}/tracks/upload`);
    xhr.withCredentials = true;
    xhr.setRequestHeader("Content-Type", file.type || "application/octet-stream");
    xhr.setRequestHeader("X-File-Name", encodeURIComponent(file.name));
    xhr.setRequestHeader("Accept-Language", requestLocale());

    xhr.upload.addEventListener("progress", (event) => {
      if (event.lengthComputable) onLoaded(event.loaded);
    });

    xhr.addEventListener("load", () => {
      let parsed: unknown = null;
      try {
        parsed = JSON.parse(xhr.responseText);
      } catch {}

      if (xhr.status !== 401 && isUploadResult(parsed)) {
        resolve(parsed);
        return;
      }

      // A truncated success response can also mean the file was committed.
      if ((xhr.status >= 200 && xhr.status < 300) || GATEWAY_STATUSES.has(xhr.status)) {
        reject(new TransientUploadError(xhr.status, tr("error.unreachable")));
        return;
      }

      const problem = parsed as { detail?: string; title?: string } | null;
      reject(
        new ApiError(
          xhr.status,
          problem?.detail ?? problem?.title ?? tr("upload.failedStatus", { status: xhr.status }),
        ),
      );
    });

    const interrupted = () => reject(new TransientUploadError(0, tr("upload.noConnection")));
    xhr.addEventListener("error", interrupted);
    xhr.addEventListener("timeout", interrupted);
    xhr.addEventListener("abort", () => reject(new ApiError(0, tr("upload.cancelled"))));
    xhr.send(file);
  });
}
