// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, describe, expect, it, vi } from "vitest";
import { randomUuid } from "@/lib/randomUuid";

afterEach(() => vi.unstubAllGlobals());

describe("randomUuid", () => {
  it("uses the native UUID generator when available", () => {
    const nativeUuid = "36b8f84d-df4e-4d49-b662-bcde71a8764f";
    vi.stubGlobal("crypto", { randomUUID: () => nativeUuid });
    expect(randomUuid()).toBe(nativeUuid);
  });

  it("generates a v4 UUID with the correct variant on local HTTP", () => {
    vi.stubGlobal("crypto", { getRandomValues: (bytes: Uint8Array) => bytes.fill(0xff) });
    expect(randomUuid()).toBe("ffffffff-ffff-4fff-bfff-ffffffffffff");
  });
});
