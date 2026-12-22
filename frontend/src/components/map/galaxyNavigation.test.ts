// SPDX-License-Identifier: AGPL-3.0-only

import type { MapPoint } from "@/lib/types";
import { describe, expect, it } from "vitest";
import { GalaxyCatalog } from "./galaxyCatalog";
import { GalaxyNavigation } from "./galaxyNavigation";

function song(id: string, x: number): MapPoint {
  return { id, x, y: 0.5, z: 0.5, title: id, artist: "Artist", hasCover: false, plays: 0 };
}

const songs = [song("a", 0.1), song("b", 0.48), song("c", 0.7), song("d", 0.86)];

function setup(points = songs) {
  let time = 0;
  const nav = new GalaxyNavigation(() => time);
  nav.resize(960, 600);
  nav.setCatalog(new GalaxyCatalog(points));
  nav.setMotion(true);
  const tick = (dt: number) => {
    time += dt;
    nav.step(time);
  };
  return { nav, tick };
}

describe("3D map navigation", () => {
  it("keeps the orbit display and history in place when resuming at the same song", () => {
    const { nav, tick } = setup();
    nav.locate("b");
    tick(800);
    nav.startPilot("explore");
    expect(nav.flight).toBeNull();
    nav.togglePilot();
    nav.togglePilot();
    expect(nav.pilot).toBe("active");
    expect(nav.flight).toBeNull();
    nav.back();
    tick(800);
    expect(nav.atHome).toBe(true);
    expect(nav.canGoBack).toBe(false);
  });

  it("keeps an empty queue at the overview until a song is available", () => {
    const { nav, tick } = setup();
    nav.reset();
    nav.startPilot("follow");
    expect(nav.pilot).toBe("waiting");
    expect(nav.atHome).toBe(true);
    expect(nav.canGoBack).toBe(false);
    nav.resize(320, 680);
    nav.setPlayback("a", true);
    tick(3000);
    expect(nav.anchorId).toBe("a");
    nav.back();
    tick(800);
    expect(nav.atHome).toBe(true);
    expect(nav.camera.zoom).toBeCloseTo(1);
  });

  it("completes a full exploration loop before repeating a song", () => {
    const { nav, tick } = setup(
      Array.from({ length: 18 }, (_, i) => song(String(i), 0.025 + i * 0.05)),
    );
    nav.startPilot("explore");
    const first = nav.anchorId;
    const seen = new Set<string | null>();
    for (let i = 0; i < 18; i++) {
      seen.add(nav.anchorId);
      tick(2600);
      expect(nav.camera.target).toEqual(nav.anchor!.position);
      tick(5500);
    }
    expect(seen).toHaveLength(18);
    expect(nav.anchorId).toBe(first);
  });

  it("uses only distinct library tracks in the tour, including tiny libraries", () => {
    const empty = new GalaxyCatalog([]);
    expect(empty.stops).toHaveLength(0);
    const { nav, tick } = setup([songs[0]]);
    nav.togglePilot();
    tick(5000);
    tick(20000);
    expect(nav.anchor?.point).toBe(songs[0]);
    expect(nav.flight).toBeNull();
    const catalog = new GalaxyCatalog(songs);
    expect(new Set(catalog.stops).size).toBe(catalog.stops.length);
    expect(catalog.stops.every((star) => songs.includes(star.point))).toBe(true);
  });

  it("explores independently of a playing or paused queue until follow is selected", () => {
    const { nav, tick } = setup();
    nav.setPlayback("a", false);
    nav.startPilot("explore", "c");
    tick(3000);
    nav.setPlayback("d", true);
    expect(nav.cruising).toBe(true);
    expect(nav.anchorId).toBe("c");
    nav.setPlayback("unmapped", false);
    tick(6000);
    expect(nav.anchorId).not.toBe("c");
    expect(nav.pilot).toBe("active");
    nav.setPlayback("a", true);
    nav.startPilot("follow");
    tick(3000);
    expect(nav.anchorId).toBe("a");
  });

  it("respects the selected travel mode and does not reset on queue updates", () => {
    const { nav, tick } = setup();
    nav.togglePilot("c");
    tick(3000);
    expect(nav.anchorId).toBe("c");
    tick(6000);
    expect(nav.anchorId).not.toBe("c");
    nav.setPlayback("a", true);
    nav.startPilot("follow");
    tick(3000);
    expect(nav.camera.target).toEqual(nav.catalog.byId.get("a")!.position);
    nav.setCatalog(new GalaxyCatalog(songs.map((s) => ({ ...s, plays: 2 }))));
    nav.setPlayback("a", true);
    expect(nav.flight).toBeNull();
    tick(15000);
    expect(nav.anchorId).toBe("a");
    nav.setPlayback("a", false);
    expect(nav.cruising).toBe(false);
    nav.setPlayback("b", true);
    expect(nav.flight?.to.target).toEqual(nav.catalog.byId.get("b")!.position);
  });

  it("hands over mid-flight, stays put across track changes and resumes explicitly", () => {
    const { nav, tick } = setup();
    nav.setPlayback("a", true);
    nav.togglePilot();
    tick(490);
    const previous = nav.camera.snapshot();
    nav.interrupt();
    nav.setPlayback("b", true);
    tick(20000);
    expect(nav.camera.snapshot()).toEqual(previous);
    expect(nav.flight).toBeNull();
    expect(nav.pilot).toBe("paused");
    nav.togglePilot();
    tick(3000);
    expect(nav.pilot).toBe("active");
    expect(nav.anchorId).toBe("b");
    expect(nav.camera.target).toEqual(nav.catalog.byId.get("b")!.position);
    nav.reset();
    tick(800);
    expect(nav.pilot).toBe("off");
    expect(nav.camera.zoom).toBeCloseTo(1);
  });

  it("waits at a gap and resumes on the next mapped song or a refreshed map", () => {
    const { nav, tick } = setup();
    nav.setPlayback("a", true);
    nav.togglePilot();
    tick(4000);
    const previous = nav.camera.snapshot();
    nav.setPlayback("unmapped", true);
    tick(10000);
    expect(nav.camera.snapshot()).toEqual(previous);
    expect(nav.pilot).toBe("waiting");
    expect(nav.cruising).toBe(false);
    nav.setPlayback("b", true);
    expect(nav.pilot).toBe("active");
    expect(nav.anchorId).toBe("b");
    tick(3000);
    nav.setCatalog(new GalaxyCatalog(songs.slice(2)));
    expect(nav.pilot).toBe("waiting");
    nav.setCatalog(new GalaxyCatalog(songs));
    expect(nav.anchorId).toBe("b");
    expect(nav.pilot).toBe("active");
    nav.setPlayback("unmapped", true);
    nav.interrupt();
    nav.setPlayback("c", true);
    expect(nav.pilot).toBe("paused");
    expect(nav.flight).toBeNull();
  });

  it("reframes the overview and the focused neighbourhood after rotating a phone", () => {
    const { nav, tick } = setup([song("a", 0.05), song("b", 0.95), song("c", 0.52)]);
    nav.resize(844, 211);
    nav.locate("a");
    tick(800);
    nav.locate("b");
    tick(800);
    nav.resize(390, 500);
    nav.back();
    tick(800);
    expect(nav.anchorId).toBe("a");
    expect(nav.camera.target).toEqual(nav.anchor!.position);
    nav.back();
    tick(800);
    expect(nav.camera.zoom).toBeCloseTo(1);
    expect(nav.catalog.positions.every(nav.camera.project())).toBe(true);
    nav.resize(844, 211);
    expect(nav.camera.zoom).toBeCloseTo(1);
  });

  it("restores relative zoom in a manual view after a viewport change", () => {
    const { nav, tick } = setup();
    nav.zoomBy(1.7);
    tick(400);
    nav.locate("b");
    tick(800);
    nav.resize(320, 680);
    nav.back();
    tick(800);
    expect(nav.camera.zoom).toBeCloseTo(1.7);
  });

  it("groups a wheel gesture into one previous view and restores its focal track", () => {
    const { nav, tick } = setup();
    nav.locate("a");
    tick(900);
    const before = nav.camera.snapshot();
    for (let i = 0; i < 5; i++) {
      nav.beginGesture(true);
      nav.camera.zoomAt(1.05, { x: 40, y: 20 });
      tick(80);
    }
    nav.back();
    tick(750);
    expect(nav.camera.snapshot()).toEqual(before);
    expect(nav.anchorId).toBe("a");
    nav.back();
    tick(750);
    expect(nav.canGoBack).toBe(false);
    expect(nav.camera.zoom).toBeCloseTo(1);
  });

  it("respects reduced motion without losing track following", () => {
    const { nav, tick } = setup();
    nav.setMotion(false);
    nav.setPlayback("c", true);
    nav.togglePilot();
    expect(nav.camera.target).toEqual(nav.catalog.byId.get("c")!.position);
    expect(nav.cruising).toBe(false);
    nav.setPlayback("b", true);
    expect(nav.flight).toBeNull();
    expect(nav.camera.target).toEqual(nav.catalog.byId.get("b")!.position);
    const before = nav.camera.snapshot();
    tick(50000);
    expect(nav.camera.snapshot()).toEqual(before);
    nav.setPlayback(null, false);
    expect(nav.pilot).toBe("waiting");
    expect(nav.camera.snapshot()).toEqual(before);
  });
});
