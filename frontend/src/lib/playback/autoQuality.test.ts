// SPDX-License-Identifier: AGPL-3.0-only
import { expect, it, vi } from "vitest";
import { autoQualityEnabled, setAutoQuality } from "./autoQuality";
import { mediaUrl } from "@/lib/media";
vi.mock("@/lib/storage", () => {
  const data = new Map<string, string>();
  return {
    readStored: (key: string) => data.get(key) ?? null,
    writeStored: (key: string, value: string) => data.set(key, value),
  };
});
it("persists opting out and back in", () => {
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
