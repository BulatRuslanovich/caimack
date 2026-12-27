// SPDX-License-Identifier: AGPL-3.0-only

import { Vector3 } from "three";
import { describe, expect, it, vi } from "vitest";
import { coverTile } from "./covers";
import { GalaxyCatalog, type GalaxyStar } from "./galaxyCatalog";
import { GalaxyNavigation } from "./galaxyNavigation";
import type { GalaxyContent } from "./galaxyObjects";
import { OrbitGroup } from "./galaxyOrbits";
import { createGalaxyOverlay } from "./galaxyOverlay";

vi.mock("./covers", () => ({ coverTile: vi.fn(() => null) }));

function star(index: number, x: number, y: number): GalaxyStar {
  const position = new Vector3(x, y, 0);
  return {
    index,
    position,
    tint: [50, 150, 240],
    beacon: false,
    point: {
      id: String(index),
      title: "Test",
      artist: "Artist",
      plays: 0,
      hasCover: false,
      x,
      y,
      z: 0,
    },
  };
}
const first = star(0, 55, 0);
const second = star(1, 0, 100);
const third = star(2, -145, -22);
const neighbours = [first, second, third];
const project = (v: Vector3) => ({ x: v.x + 200, y: v.y + 200, depth: 300 - v.z });
const visible = () => true;

describe("track orbits", () => {
  it("keeps the original tracks when another candidate enters the viewport", () => {
    const group = new OrbitGroup();
    const focus = star(10, 0, 0);
    const extra = star(5, -45, 0);
    const candidates = [extra, ...neighbours];
    const start = group.project(focus, candidates, project, (p) => p.x !== 155);
    expect(start.map((o) => o.star)).toEqual(neighbours);
    const after = group.project(focus, candidates, project, visible);
    expect(after.map((o) => o.star)).toEqual(neighbours);
    const hidden = group.project(focus, candidates, project, (p) => p.x !== 255);
    expect(hidden.map((o) => o.star)).toEqual([second, third]);
    const reordered = candidates.map((s) => ({ ...s, index: s.index + 1 }));
    const restored = group.project(focus, reordered, project, visible);
    expect(restored.map((o) => o.star.point.id)).toEqual(start.map((o) => o.star.point.id));
    group.clear();
    expect(group.project(focus, candidates, project, visible)[0].star).toBe(extra);
  });

  it("keeps a track clickable while artwork is unavailable and removes it behind controls", () => {
    const nav = new GalaxyNavigation();
    const centre = { ...first.point, x: 0.5, y: 0.5, z: 0.5 };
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
      layers: new Set(["orbits", "covers"]),
    };
    const context = {
      clearRect: vi.fn(),
      drawImage: vi.fn(),
      arc: vi.fn(),
      fill: vi.fn(),
      save: vi.fn(),
      restore: vi.fn(),
      stroke: vi.fn(),
      lineTo: vi.fn(),
      moveTo: vi.fn(),
      beginPath: vi.fn(),
      closePath: vi.fn(),
      createRadialGradient: () => ({ addColorStop: vi.fn() }),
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
    expect(coverTile).toHaveBeenCalledWith(song, expect.any(Function));
    expect(overlay.hit(at, false)?.star.point).toBe(song);

    vi.mocked(coverTile).mockReturnValueOnce({} as HTMLCanvasElement);
    draw();
    expect(overlay.hit({ ...at, x: at.x + 20 }, true)?.star.point).toBe(song);

    blocked = true;
    draw();
    expect(overlay.hit(at, true)).toBeUndefined();
  });
});
