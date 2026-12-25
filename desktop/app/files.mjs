// SPDX-License-Identifier: AGPL-3.0-only
import { createGunzip } from "node:zlib";
import { httpError } from "./server.mjs";
import { createHash } from "node:crypto";
import { createReadStream, createWriteStream } from "node:fs";
import { lstat, mkdir, open, rm, statfs } from "node:fs/promises";
import { dirname } from "node:path";
import { Readable, Transform } from "node:stream";
import { pipeline } from "node:stream/promises";

export async function fileInfo(path) {
  try {
    const stat = await lstat(path);
    return stat.isFile() ? stat : null;
  } catch (reason) {
    if (reason.code === "ENOENT") return null;
    throw reason;
  }
}

export async function fileHash(path, signal) {
  const hash = createHash("sha256");
  for await (const bytes of createReadStream(path, { signal }))
    hash.update(bytes);
  return hash.digest("hex");
}

export async function checkedBody(response) {
  if (!response.ok || !response.body) {
    await response.body?.cancel();
    throw httpError(response);
  }
  return response.body;
}

export async function transfer(
  response,
  target,
  { offset = 0, onProgress, signal } = {},
) {
  const body = await checkedBody(response);
  let received = offset;
  const observer = new Transform({
    transform(chunk, _encoding, next) {
      received += chunk.length;
      try {
        onProgress?.(received);
        next(null, chunk);
      } catch (reason) {
        next(reason);
      }
    },
  });
  await pipeline(
    Readable.fromWeb(body),
    observer,
    createWriteStream(target, { flags: offset ? "a" : "w", mode: 0o600 }),
    { signal },
  );
  const file = await open(target, "r+");
  try {
    await file.sync();
  } finally {
    await file.close();
  }
  return received;
}

export async function download(
  request,
  target,
  { etag, total, exact = false, signal, onProgress, onHeaders } = {},
) {
  await mkdir(dirname(target), { recursive: true, mode: 0o700 });
  const saved =
    etag || total !== undefined ? ((await fileInfo(target))?.size ?? 0) : 0;
  let offset = etag ? saved : 0;
  if (total !== undefined && offset > total) offset = 0;
  if (exact && total !== undefined && offset === total && offset > 0)
    return { etag, size: total, resumed: true };
  if (total !== undefined && total > saved) {
    const space = await statfs(dirname(target));
    if (total - saved > space.bavail * space.bsize)
      throw Object.assign(
        new Error("Not enough disk space to finish the download."),
        { code: "ENOSPC" },
      );
  }

  let response = await request(
    offset ? { Range: "bytes=" + offset + "-", "If-Range": etag } : {},
  );
  if (offset && response.status === 416) {
    await response.body?.cancel();
    offset = 0;
    response = await request({});
  }
  await checkedBody(response);
  if (
    ![200, 206].includes(response.status) ||
    !["identity", null].includes(response.headers.get("content-encoding"))
  ) {
    await response.body.cancel();
    throw new Error("Unexpected audio response.");
  }
  const incomingEtag = response.headers.get("etag");
  const contentRange = /^bytes (\d+)-(\d+)\/(\d+)$/.exec(
    response.headers.get("content-range") ?? "",
  );
  if (
    response.status === 206 &&
    (!offset ||
      !contentRange ||
      Number(contentRange[1]) !== offset ||
      (total !== undefined && Number(contentRange[3]) !== total) ||
      Number(contentRange[2]) + 1 !== Number(contentRange[3]) ||
      (response.headers.has("content-length") &&
        Number(response.headers.get("content-length")) !==
          Number(contentRange[3]) - offset) ||
      incomingEtag !== etag)
  ) {
    await response.body.cancel();
    if (!exact) await rm(target, { force: true });
    throw new Error("The server returned an invalid audio range.");
  }
  if (response.status !== 206) offset = 0;
  const length = response.headers.get("content-length");
  const expected =
    response.status === 206
      ? Number(contentRange[3])
      : length === null
        ? undefined
        : Number(length);
  if (exact && (incomingEtag !== etag || expected !== total)) {
    await response.body.cancel();
    throw new Error(
      "The audio version or size changed during synchronization.",
    );
  }
  // Never persist a new validator beside bytes from the previous representation.
  try {
    if (!offset && etag && incomingEtag !== etag)
      await rm(target, { force: true });
    onHeaders?.(
      incomingEtag,
      expected ?? null,
      response.headers.get("content-type"),
    );
  } catch (reason) {
    await response.body.cancel();
    throw reason;
  }
  const size = await transfer(response, target, { offset, onProgress, signal });
  if (size === 0 || (expected !== undefined && size !== expected)) {
    throw new Error("The download is incomplete.");
  }
  return { etag: incomingEtag, size, resumed: offset > 0 };
}

export async function serveFile(
  request,
  path,
  contentType,
  etag,
  expectedSize,
) {
  const stat = await fileInfo(path);
  if (!stat || (expectedSize != null && stat.size !== expectedSize))
    return null;
  const size = stat.size;
  const headers = new Headers({
    "content-type": contentType,
    "accept-ranges": "bytes",
    "cache-control": "no-store",
    "x-content-type-options": "nosniff",
  });
  if (etag) headers.set("etag", etag);
  const validator = request.headers.get("if-range");
  const wanted =
    validator === null || (validator.startsWith('"') && validator === etag)
      ? request.headers.get("range")
      : null;
  let start = 0;
  let end = size - 1;
  if (wanted) {
    const bounds = /^bytes=(\d*)-(\d*)$/.exec(wanted);
    if (bounds && (bounds[1] || bounds[2])) {
      start = bounds[1]
        ? Number(bounds[1])
        : Math.max(0, size - Number(bounds[2]));
      end = bounds[1] && bounds[2] ? Math.min(end, Number(bounds[2])) : end;
    }
    if (
      !bounds ||
      (!bounds[1] && !bounds[2]) ||
      start > end ||
      !Number.isSafeInteger(start)
    ) {
      headers.set("content-range", "bytes */" + size);
      return new Response(null, { status: 416, headers });
    }
    headers.set("content-range", `bytes ${start}-${end}/${size}`);
  }
  const length = Math.max(0, end - start + 1);
  headers.set("content-length", String(length));
  const body =
    length && request.method !== "HEAD"
      ? Readable.toWeb(createReadStream(path, { start, end }))
      : null;
  return new Response(body, { status: wanted ? 206 : 200, headers });
}

export async function receiveExport(
  response,
  target,
  signal,
  limit = 1024 ** 3,
) {
  const body = await checkedBody(response);
  const encoding = response.headers.get("content-encoding") ?? "identity";
  if (response.status !== 200 || !["gzip", "identity"].includes(encoding)) {
    await body.cancel();
    throw new Error("Unexpected library response encoding.");
  }
  const counts = { wire: 0, decoded: 0 };
  const counter = (key) =>
    new Transform({
      transform(chunk, _encoding, done) {
        counts[key] += chunk.length;
        if (key === "decoded" && counts.decoded > limit)
          return done(new Error("Library export exceeds the size limit."));
        done(null, chunk);
      },
    });
  const streams = [Readable.fromWeb(body), counter("wire")];
  if (encoding === "gzip") streams.push(createGunzip());
  await pipeline(
    ...streams,
    counter("decoded"),
    createWriteStream(target, { mode: 0o600 }),
    { signal },
  );
  if (
    response.headers.has("content-length") &&
    Number(response.headers.get("content-length")) !== counts.wire
  )
    throw new Error("The library response is incomplete.");
  return counts;
}
