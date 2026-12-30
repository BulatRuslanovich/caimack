// SPDX-License-Identifier: AGPL-3.0-only
import { expect, it, vi } from "vitest";
import { autoQualityEnabled, setAutoQuality } from "./autoQuality";
import { sourceKeyOf } from "./audioSource";
import { mediaUrl } from "@/lib/media";

it("persists opting out and back in", ({ onTestFinished }) => {
  const data = new Map<string, string>();
  vi.stubGlobal("window", {
    localStorage: { getItem: data.get.bind(data), setItem: data.set.bind(data) },
  });
  onTestFinished(() => {
    vi.unstubAllGlobals();
  });
  expect(autoQualityEnabled()).toBe(true);
  setAutoQuality(false);
  expect(autoQualityEnabled()).toBe(false);
  setAutoQuality(true);
  expect(autoQualityEnabled()).toBe(true);
});
it("requests a single fixed HLS tier without changing the default URL", () => {
  expect(mediaUrl.hls("example", "Normal", true)).toContain("maxQuality=Normal&fixedQuality=true");
  expect(mediaUrl.hls("example", "Normal")).not.toContain("fixedQuality");
});

it("invalidates preloaded, progressive and adaptive audio for a replacement", () => {
  const old = { id: "track", mediaVersion: "before" };
  const next = { ...old, mediaVersion: "after" };
  expect(sourceKeyOf(old, "Normal", false, 1)).not.toBe(sourceKeyOf(next, "Normal", false, 1));
  expect(mediaUrl.stream(next.id, next.mediaVersion)).toContain("/stream?v=after");
  expect(mediaUrl.hls(next.id, "Normal", true, next.mediaVersion)).toContain(
    "maxQuality=Normal&fixedQuality=true&v=after",
  );
});
