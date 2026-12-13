// SPDX-License-Identifier: AGPL-3.0-only

import { NextRequest } from "next/server";
import { afterEach, expect, it, vi } from "vitest";
import { proxy } from "./proxy";

afterEach(() => vi.unstubAllGlobals());

it("keeps all renewed cookies when redirecting away from login", async () => {
  const cookies = ["ms_access=new-access; Path=/", "ms_refresh=new-refresh; Path=/; HttpOnly"];
  const headers = new Headers();
  for (const cookie of cookies) headers.append("set-cookie", cookie);
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response(null, { headers })));
  const request = new NextRequest("https://caimack.test/login", {
    headers: { cookie: "ms_refresh=old" },
  });
  const response = await proxy(request);
  expect(response.headers.get("location")).toBe("https://caimack.test/");
  expect(response.headers.getSetCookie()).toEqual(cookies);
});
