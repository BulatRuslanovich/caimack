// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import type { Track, UploadProbeFile, UploadProbeResult } from "@/lib/types";

const checkUpload = vi.fn<(files: UploadProbeFile[]) => Promise<UploadProbeResult>>();

vi.mock("../api", () => ({
  api: { checkUpload: (files: UploadProbeFile[]) => checkUpload(files) },
}));
const readTags = vi.fn<() => Promise<{ title?: string; artist?: string }>>();
vi.mock("./audioTags", () => ({ readAudioTags: () => readTags() }));
const hash = vi.fn(async () => "a".repeat(64));
vi.mock("./fileHash", () => ({ sha256File: () => hash() }));

const { checkAgainstLibrary, fileKey, isDuplicate, findInLibrary } = await import("./uploadCheck");

function audio(name: string): File {
  return new File(["something"], name);
}

describe("checkAgainstLibrary", () => {
  beforeEach(() => {
    checkUpload.mockReset();
    hash.mockClear();
    readTags.mockResolvedValue({});
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("reports files as unchecked rather than new when the check fails", async () => {
    checkUpload.mockRejectedValue(new Error("offline"));

    const file = audio("song.mp3");
    const checks = await checkAgainstLibrary([file]);

    expect(checks[fileKey(file)]).toEqual({ state: "failed" });
  });

  it("does not pass off a short answer as a verdict on every file", async () => {
    checkUpload.mockResolvedValue({
      files: [{ fileName: "one.mp3", verdict: "New", basis: "Hash" }],
    });

    const files = [audio("one.mp3"), audio("two.mp3")];
    const checks = await checkAgainstLibrary(files);

    expect(checks[fileKey(files[0])].state).toBe("checked");
    expect(checks[fileKey(files[1])]).toEqual({ state: "failed" });
  });

  it("carries the match and the basis the server reported", async () => {
    checkUpload.mockResolvedValue({
      files: [
        { fileName: "dupe.mp3", verdict: "Duplicate", basis: "Hash" },
        { fileName: "bare.mp3", verdict: "New", basis: "None" },
      ],
    });

    const files = [audio("dupe.mp3"), audio("bare.mp3")];
    const checks = await checkAgainstLibrary(files);

    expect(isDuplicate(checks[fileKey(files[0])])).toBe(true);
    expect(checks[fileKey(files[1])]).toEqual({
      state: "checked",
      verdict: "New",
      basis: "None",
      match: null,
    });
  });

  it.each([
    ["song.mp3", 120.7, 121],
    ["song.flac", NaN, undefined],
  ] as const)("keeps %s pending when only the tags match", async (name, duration, expected) => {
    readTags.mockResolvedValue({ title: "Song", artist: "Band" });
    const revoke = vi.spyOn(URL, "revokeObjectURL");
    vi.stubGlobal(
      "Audio",
      class {
        duration = duration;
        onloadedmetadata?: () => void;
        set src(_url: string) {
          this.onloadedmetadata?.();
        }
        removeAttribute() {}
      },
    );
    const file = audio(name);
    const match = { id: "another-recording" } as Track;
    checkUpload.mockResolvedValue({
      files: [{ fileName: name, verdict: "PossibleMatch", basis: "Tags", match }],
    });
    const checks = await checkAgainstLibrary([file]);
    expect(checkUpload).toHaveBeenCalledWith([
      {
        fileName: name,
        title: "Song",
        artist: "Band",
        contentHash: "a".repeat(64),
        durationSeconds: expected,
      },
    ]);
    expect(revoke).toHaveBeenCalledOnce();
    expect(isDuplicate(checks[fileKey(file)])).toBe(false);
    await expect(findInLibrary(file)).rejects.toThrow("inconclusive");
  });

  it("only retries on a confirmed hash miss and recovers exact duplicates", async () => {
    const file = audio("song.mp3");
    const match = { id: "stored" } as Track;
    checkUpload
      .mockResolvedValueOnce({ files: [{ fileName: file.name, verdict: "New", basis: "Hash" }] })
      .mockResolvedValueOnce({
        files: [{ fileName: file.name, verdict: "Duplicate", basis: "Hash", match }],
      })
      .mockRejectedValueOnce(new Error("offline"));
    expect(await findInLibrary(file)).toBeNull();
    expect(checkUpload).toHaveBeenCalledWith([
      { fileName: file.name, contentHash: "a".repeat(64) },
    ]);
    expect(await findInLibrary(file)).toEqual(match);
    await expect(findInLibrary(file)).rejects.toThrow("offline");
    expect(hash).toHaveBeenCalledOnce();
  });
});
