// SPDX-License-Identifier: AGPL-3.0-only

import { isDesktop } from "@/desktop/runtime";
import { readStored, writeStored } from "./storage";
import type { MapProjection } from "./types";

const PROJECTION_KEY = "music-streaming.map-projection";
let webGlAvailable: boolean | undefined;

function supports3d() {
  if (isDesktop || typeof document === "undefined") return false;
  if (webGlAvailable === undefined) {
    try {
      const context = document.createElement("canvas").getContext("webgl2");
      webGlAvailable = context !== null;
      context?.getExtension("WEBGL_lose_context")?.loseContext();
    } catch {
      webGlAvailable = false;
    }
  }
  return webGlAvailable;
}

export function initialMapMode(): { projection: MapProjection; canUse3d: boolean } {
  const canUse3d = supports3d();
  return {
    projection: canUse3d && readStored(PROJECTION_KEY) !== "2d" ? "3d" : "2d",
    canUse3d,
  };
}

export function saveMapProjection(projection: MapProjection) {
  writeStored(PROJECTION_KEY, projection);
}
