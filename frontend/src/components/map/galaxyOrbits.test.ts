// SPDX-License-Identifier: AGPL-3.0-only

import { Vector3 } from "three";
import { describe, expect, it, vi } from "vitest";
import { coverTile } from "./covers";
import { GalaxyCamera } from "./galaxyCamera";
import { GalaxyCatalog, type GalaxyStar } from "./galaxyCatalog";
import { GalaxyNavigation } from "./galaxyNavigation";
import type { GalaxyContent } from "./galaxyObjects";
import { OrbitGroup, visibleCovers, visibleOrbits } from "./galaxyOrbits";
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
const origin = new Vector3();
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
    expect(restored.map((o) => o.path)).toEqual(start.map((o) => o.path));
    group.clear();
    expect(group.project(focus, candidates, project, visible)[0].star).toBe(extra);
  });

  it("can show nearby artwork on its own without obscuring a focused track", () => {
    const art = neighbours.map((s) => ({ ...s, point: { ...s.point, hasCover: true } }));
    const candidates = [first, ...art, ...art];
    expect(visibleCovers(candidates, project, visible).map((s) => s.star)).toEqual(art);
    const focus = project(first.position);
    const covers = visibleCovers(candidates, project, (p) => p.y < 250, focus);
    expect(covers.map((s) => s.star)).toEqual([art[2]]);
  });

  it("only draws circles through real, separated, visible neighbours", () => {
    const orbits = visibleOrbits(
      origin,
      [star(3, 0, 0), star(4, 4, 0), first, first, second, third],
      project,
      visible,
    );
    expect(orbits.map((o) => o.star)).toEqual(neighbours);
    for (const { star, at, path } of orbits) {
      expect(path[0]).toEqual(project(star.position));
      expect(at).toEqual(path[0]);
    }
    expect(visibleOrbits(origin, [], project, visible)).toEqual([]);
  });

  it("removes the entire orbit if its track is clipped, behind a control or overlaps the centre", () => {
    const blocked = visibleOrbits(origin, neighbours, project, (p) => p.x < 250);
    expect(blocked.some((o) => o.star === first)).toBe(false);
    const all = visibleOrbits(origin, neighbours, project, visible);
    expect(blocked[0].path).toEqual(all[1].path);
    expect(visibleOrbits(origin, [first], (p) => (p.x > 50 ? null : project(p)), visible)).toEqual(
      [],
    );
    expect(visibleOrbits(origin, [first], (p) => (p.x < -40 ? null : project(p)), visible)).toEqual(
      [],
    );
    expect(visibleOrbits(origin, [first], project, (p) => p.x !== 200)).toEqual([]);
    expect(visibleOrbits(origin, [star(5, 2, 2)], project, visible)).toEqual([]);
  });

  it("keeps every marker on its orbit in perspective as the camera moves", () => {
    const camera = new GalaxyCamera();
    camera.resize(800, 600, origin, [origin]);
    camera.apply(camera.focus(origin, 0.035));
    const stars = neighbours.map((s) => ({
      ...s,
      position: s.position.clone().multiplyScalar(0.0004),
    }));
    let seen = 0;
    for (let i = 0; i < 60; i++) {
      camera.rotate(0.11, 0, origin);
      const projection = camera.project();
      const orbits = visibleOrbits(origin, stars, projection, visible);
      for (const orbit of orbits) {
        expect(orbit.path[0]).toEqual(projection(orbit.star.position));
        expect(orbit.at).toEqual(orbit.path[0]);
        seen++;
      }
    }
    expect(seen).toBeGreaterThan(60);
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
    expect(context.moveTo).toHaveBeenCalledWith(at.x, at.y);
    expect(context.arc).toHaveBeenCalledWith(at.x, at.y, expect.any(Number), 0, Math.PI * 2);
    expect(context.fill).toHaveBeenCalledOnce();
    expect(overlay.hit(at, false)?.star.point).toBe(song);

    vi.mocked(coverTile).mockReturnValueOnce({} as HTMLCanvasElement);
    draw();
    expect(context.drawImage).toHaveBeenCalledOnce();
    expect(overlay.hit({ ...at, x: at.x + 20 }, true)?.star.point).toBe(song);

    context.moveTo.mockClear();
    blocked = true;
    draw();
    expect(context.moveTo).not.toHaveBeenCalled();
    expect(overlay.hit(at, true)).toBeUndefined();
  });
});
