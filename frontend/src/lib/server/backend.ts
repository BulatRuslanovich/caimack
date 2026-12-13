// SPDX-License-Identifier: AGPL-3.0-only

export function backendOrigin(): string {
  return process.env.BACKEND_INTERNAL_URL ?? "http://127.0.0.1:5199";
}

export function proxyApiInDev(): boolean {
  return process.env.NODE_ENV === "development" && process.env.NEXT_DISABLE_API_PROXY !== "1";
}
