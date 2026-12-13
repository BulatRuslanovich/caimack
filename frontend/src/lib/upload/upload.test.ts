// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { activateLocale } from "@/lib/i18n";
import { en } from "@/lib/i18n/en";
import type { Track, UploadResult } from "@/lib/types";
import { uploadFiles } from "./upload";

type Reply = "drop" | { status: number; body: unknown };

class FakeXhr {
  static replies: Reply[] = [];
  static sent = 0;

  status = 0;
  responseText = "";
  withCredentials = false;
  upload = { addEventListener: () => {} };
  private listeners: Record<string, () => void> = {};

  open() {}
  setRequestHeader() {}

  addEventListener(type: string, listener: () => void) {
    this.listeners[type] = listener;
  }

  send() {
    FakeXhr.sent += 1;
    const reply = FakeXhr.replies.shift() ?? "drop";

    queueMicrotask(() => {
      if (reply === "drop") {
        this.listeners.error?.();
        return;
      }

      this.status = reply.status;
      this.responseText = JSON.stringify(reply.body);
      this.listeners.load?.();
    });
  }
}

const track = { id: "t1", title: "Song" } as Track;
const stored: UploadResult = { uploaded: [track], failed: [] };

async function upload(findUploaded: (file: File) => Promise<Track | null> = async () => null) {
  const pending = uploadFiles(
    [new File(["x"], "song.mp3")],
    () => {},
    () => {},
    findUploaded,
  );
  await vi.runAllTimersAsync();
  return pending;
}

describe("uploadFiles", () => {
  beforeEach(() => {
    activateLocale("en", en);
    vi.useFakeTimers();
    vi.stubGlobal("XMLHttpRequest", FakeXhr);
    FakeXhr.replies = [];
    FakeXhr.sent = 0;
  });

  afterEach(() => {
    activateLocale("en", undefined);
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("sends the file again after the connection drops", async () => {
    FakeXhr.replies = ["drop", { status: 200, body: stored }];

    const result = await upload();

    expect(result.uploaded).toEqual([track]);
    expect(FakeXhr.sent).toBe(2);
  });

  it("does not resend a file the server stored before the connection dropped", async () => {
    FakeXhr.replies = ["drop"];

    const result = await upload(() => Promise.resolve(track));

    expect(result).toEqual(stored);
    expect(FakeXhr.sent).toBe(1);
  });

  it("retries a gateway that is briefly unavailable", async () => {
    FakeXhr.replies = [
      { status: 502, body: null },
      { status: 200, body: stored },
    ];

    const result = await upload();

    expect(result.uploaded).toEqual([track]);
  });

  it("refreshes the session on 401 before sending again", async () => {
    const refresh = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
    vi.stubGlobal("fetch", refresh);
    FakeXhr.replies = [
      { status: 401, body: null },
      { status: 200, body: stored },
    ];
    expect(await upload()).toEqual(stored);
    expect(refresh).toHaveBeenCalledOnce();
    expect(FakeXhr.sent).toBe(2);
  });

  it("recognizes a late commit when the retry conflicts", async () => {
    const failed = [{ fileName: "song.mp3", reason: "duplicate", code: "conflict" }];
    FakeXhr.replies = ["drop", { status: 409, body: { uploaded: [], failed } }];
    const lookup = vi.fn().mockResolvedValueOnce(null).mockResolvedValue(track);
    expect(await upload(lookup)).toEqual(stored);
    expect(lookup).toHaveBeenCalledTimes(2);
    expect(FakeXhr.sent).toBe(2);
  });

  it("does not retry a file the server refused", async () => {
    FakeXhr.replies = [{ status: 500, body: { detail: "broken" } }];

    const result = await upload();

    expect(result.failed).toEqual([{ fileName: "song.mp3", reason: "broken" }]);
    expect(FakeXhr.sent).toBe(1);
  });

  it("gives up after a few attempts and reports the file as failed", async () => {
    const result = await upload();

    expect(result.uploaded).toEqual([]);
    expect(result.failed).toEqual([
      { fileName: "song.mp3", reason: en["upload.noConnection"], code: "outcomeUnknown" },
    ]);
    expect(FakeXhr.sent).toBe(4);
  });

  it.each([
    [400, undefined],
    [400, "invalidFile"],
    [409, "conflict"],
    [413, "tooLarge"],
    [500, "internal"],
  ] as const)("preserves the server failure on HTTP %i (%s)", async (status, code) => {
    const body = { uploaded: [], failed: [{ fileName: "song.mp3", reason: "refused", code }] };
    FakeXhr.replies = [{ status, body }];
    const lookup = vi.fn();
    expect(await upload(lookup)).toEqual(body);
    expect(lookup).not.toHaveBeenCalled();
    expect(FakeXhr.sent).toBe(1);
  });

  it("counts a committed track without retrying when the server could not load its details", async () => {
    const body = { uploaded: [], failed: [], acceptedTrackIds: ["t1"] };
    FakeXhr.replies = [{ status: 201, body }];
    expect(await upload()).toEqual(body);
    expect(FakeXhr.sent).toBe(1);
  });

  it.each([
    { status: 200, body: null },
    {
      status: 500,
      body: {
        uploaded: [],
        failed: [{ fileName: "song.mp3", code: "outcomeUnknown", reason: "unconfirmed" }],
      },
    },
  ])("checks a lost or uncertain response on HTTP $status", async (reply) => {
    FakeXhr.replies = [reply];
    const lookup = vi.fn().mockRejectedValueOnce(new Error("offline")).mockResolvedValue(track);
    expect(await upload(lookup)).toEqual(stored);
    expect(lookup).toHaveBeenCalledTimes(2);
    expect(FakeXhr.sent).toBe(1);
  });

  it("does not resend while the hash check is unavailable", async () => {
    const result = await upload(vi.fn().mockRejectedValue(new Error("offline")));
    expect(result.failed[0].code).toBe("outcomeUnknown");
    expect(FakeXhr.sent).toBe(1);
  });

  it("checks even after losing the last response", async () => {
    const lookup = vi
      .fn()
      .mockResolvedValueOnce(null)
      .mockResolvedValueOnce(null)
      .mockResolvedValueOnce(null)
      .mockResolvedValue(track);
    expect(await upload(lookup)).toEqual(stored);
    expect(FakeXhr.sent).toBe(4);
  });

  it("uses the proxy problem when a 413 has no upload result", async () => {
    FakeXhr.replies = [{ status: 413, body: { detail: "proxy limit" } }];
    expect((await upload()).failed[0].reason).toBe("proxy limit");
    expect(FakeXhr.sent).toBe(1);
  });
});
