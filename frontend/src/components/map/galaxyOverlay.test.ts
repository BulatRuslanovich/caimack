// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it, vi } from "vitest";
import { GalaxyCatalog } from "./galaxyCatalog";
import { GalaxyNavigation } from "./galaxyNavigation";
import type { GalaxyContent } from "./galaxyObjects";
import { createGalaxyOverlay } from "./galaxyOverlay";

const coverTile = vi.hoisted(() => vi.fn<() => HTMLCanvasElement | null>(() => null));
vi.mock("./covers", () => ({ createCoverTiles: () => ({ get: coverTile }) }));

describe("3D map cover selection", () => {
  it("only exposes loaded, unobstructed covers as additional hit targets", () => {
    const nav = new GalaxyNavigation();
    const centre = {
      id: "centre",
      title: "Test",
      artist: "Artist",
      plays: 0,
      hasCover: false,
      x: 0.5,
      y: 0.5,
      z: 0.5,
    };
    const song = { ...centre, id: "neighbour", x: 0.54, hasCover: true };
    nav.resize(800, 600);
    nav.setCatalog(new GalaxyCatalog([centre, song]));
    nav.locate(centre.id);
    const content: GalaxyContent = {
      pickedId: centre.id,
      nowPlayingId: null,
      playing: false,
      highlightGenre: null,
      selectedIds: null,
      route: null,
      path: null,
      layers: new Set(["covers"]),
    };
    const context = {
      clearRect: vi.fn(),
      drawImage: vi.fn(),
    };
    const at = nav.camera.project()(nav.catalog.byId.get(song.id)!.position)!;
    const panel = {
      getBoundingClientRect: () => ({
        left: at.x - 20,
        right: at.x + 20,
        top: 0,
        bottom: 600,
        width: 40,
      }),
    };
    let blocked = false;
    const canvas = {
      getContext: () => context,
      getBoundingClientRect: () => ({ x: 0, y: 0, width: 800, height: 600 }),
      closest: () => ({ querySelectorAll: () => (blocked ? [panel] : []) }),
    } as unknown as HTMLCanvasElement;
    const overlay = createGalaxyOverlay(canvas, vi.fn());
    const draw = () => overlay.draw(nav, content, false, 0, false);
    draw();
    expect(coverTile).toHaveBeenCalledWith(song);
    expect(overlay.hit(at, false)).toBeUndefined();

    coverTile.mockReturnValueOnce({} as HTMLCanvasElement);
    draw();
    expect(overlay.hit({ ...at, x: at.x + 20 }, true)?.star.point).toBe(song);

    blocked = true;
    draw();
    expect(overlay.hit(at, true)).toBeUndefined();
  });
});
