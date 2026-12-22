// SPDX-License-Identifier: AGPL-3.0-only

import type { Spot } from "@/lib/libraryMap";
import type { MapPoint } from "@/lib/types";
import { Scene, Vector3, WebGLRenderer } from "three";
import { GalaxyCatalog } from "./galaxyCatalog";
import { GalaxyInertia } from "./galaxyInertia";
import { galaxyPosition, lassoGalaxyPoints, pickGalaxyPoint } from "./galaxyMath";
import { createGalaxyMinimap } from "./galaxyMinimap";
import { GalaxyNavigation, type Pilot, type PilotMode } from "./galaxyNavigation";
import { createGalaxyObjects, type GalaxyContent } from "./galaxyObjects";
import { createGalaxyOverlay } from "./galaxyOverlay";
import { readPalette } from "./paint";

const AMBIENT_FRAME_MS = 1000 / 30;
const ROTATION = 0.006;
const ARROW_PAN: Partial<Record<string, [number, number]>> = {
  ArrowLeft: [60, 0],
  ArrowRight: [-60, 0],
  ArrowUp: [0, 60],
  ArrowDown: [0, -60],
};
const TRAVEL_KEYS: Partial<Record<string, [number, number, number]>> = {
  KeyA: [-1, 0, 0],
  KeyD: [1, 0, 0],
  KeyQ: [0, -1, 0],
  KeyE: [0, 1, 0],
  KeyW: [0, 0, -1],
  KeyS: [0, 0, 1],
};

export interface GalaxyViewState {
  pilot: Pilot;
  mode: PilotMode;
  canGoBack: boolean;
  zoom: number;
  anchorId: string | null;
}

export function createGalaxyScene(
  canvas: HTMLCanvasElement,
  overlayCanvas: HTMLCanvasElement,
  minimapCanvas: HTMLCanvasElement,
  events: {
    onView: (state: GalaxyViewState) => void;
    onNavigate: () => void;
    onUnavailable: () => void;
  },
) {
  const context = canvas.getContext("webgl2", {
    alpha: true,
    antialias: false,
    depth: false,
    powerPreference: "high-performance",
  });
  if (!context) throw new Error("WebGL 2 is unavailable");
  const renderer = new WebGLRenderer({ canvas, context, alpha: true });
  const ratio = Math.min(1.5, window.devicePixelRatio || 1);
  renderer.setPixelRatio(ratio);
  const [, maxPointSize] = context.getParameter(context.ALIASED_POINT_SIZE_RANGE) as Float32Array;
  const scene = new Scene();
  const objects = createGalaxyObjects(scene, ratio, maxPointSize);
  const overlay = createGalaxyOverlay(overlayCanvas, invalidate);
  const minimap = createGalaxyMinimap(minimapCanvas);
  const nav = new GalaxyNavigation();
  const camera = nav.camera;
  const travel = new Vector3();
  const inertia = new GalaxyInertia();
  const heldKeys = new Map<string, [number, number, number]>();
  let travelAt = 0;
  let width = 0;
  let height = 0;
  let dirty = true;
  let frame: number | null = null;
  let lastDraw = 0;
  let disposed = false;
  let selecting = false;
  let motion = false;
  let content: GalaxyContent | undefined;
  let palette = readPalette(canvas);

  function draw(now: number) {
    frame = null;
    const pulse =
      motion &&
      !selecting &&
      content?.playing &&
      content.nowPlayingId &&
      nav.catalog.byId.has(content.nowPlayingId);
    if (
      !dirty &&
      !nav.flight &&
      !inertia.active &&
      !heldKeys.size &&
      now - lastDraw < AMBIENT_FRAME_MS
    ) {
      schedule();
      return;
    }
    lastDraw = now;
    if (nav.flight || nav.cruising) {
      nav.step(now);
      dirty = true;
    }
    if (inertia.active) {
      const { dx, dy, spin } = inertia.step(now);
      move(dx, dy, spin);
      dirty = true;
    }
    if (heldKeys.size) {
      travel.set(0, 0, 0);
      for (const [x, y, z] of heldKeys.values()) {
        travel.x += x;
        travel.y += y;
        travel.z += z;
      }
      translate(Math.min(0.05, Math.max(0, (now - travelAt) / 1000)));
      travelAt = now;
      dirty = true;
    }
    const flight = nav.flight;
    const boost = flight?.curved
      ? Math.sin((Math.PI * Math.max(0, now - flight.start)) / flight.duration)
      : 0;
    objects.updateTime(pulse ? now * 0.004 : 0, boost);
    renderer.render(scene, camera.lens);
    if (dirty) {
      dirty = false;
      events.onView({
        pilot: nav.pilot,
        mode: nav.mode,
        canGoBack: nav.canGoBack,
        zoom: camera.zoom,
        anchorId: nav.anchorId,
      });
      if (content) {
        minimap(
          nav.catalog,
          camera,
          palette.light,
          !selecting && !nav.atHome && content.layers.has("minimap"),
        );
        overlay.draw(nav, content, palette.light, now, selecting);
      }
    }
    if (nav.flight || nav.cruising || pulse || heldKeys.size || inertia.active) schedule();
  }

  function schedule() {
    if (!disposed && !document.hidden && width > 0 && height > 0)
      frame ??= requestAnimationFrame(draw);
  }

  function invalidate() {
    dirty = true;
    schedule();
  }

  function stopTravel() {
    heldKeys.clear();
    inertia.stop();
  }

  function action(work: () => void) {
    if (selecting) return;
    stopTravel();
    events.onNavigate();
    work();
    invalidate();
  }

  function translate(seconds: number) {
    if (travel.lengthSq() === 0 || !seconds) return;
    camera.translate(
      travel.normalize().multiplyScalar(Math.max(0.06, camera.distance * 0.92) * seconds),
    );
  }

  function move(dx: number, dy: number, spin: boolean) {
    if (!spin) return camera.pan(dx, dy);
    const picked = content?.pickedId && nav.catalog.byId.get(content.pickedId);
    const pivot = (picked || nav.anchor)?.position;
    camera.rotate(
      -dx * ROTATION,
      -dy * ROTATION,
      pivot && camera.project()(pivot) ? pivot : undefined,
    );
  }

  function pick(at: Spot, touch = false) {
    return (
      overlay.hit(at, touch) ??
      pickGalaxyPoint(
        nav.catalog.stars,
        camera.project(),
        at,
        camera.lens.position,
        touch ? 20 : 11,
      )
    );
  }

  function zoomAt(factor: number, at: Spot) {
    const hit = pick(at);
    camera.zoomAt(factor, at, hit?.star.position);
    if (hit && !content?.pickedId) nav.anchorId = hit.star.point.id;
  }

  function wheel(event: WheelEvent) {
    if (selecting) return;
    event.preventDefault();
    const box = canvas.getBoundingClientRect();
    const delta = event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? height : 1);
    const factor = Math.exp(
      Math.max(-0.45, Math.min(0.45, -delta * (event.ctrlKey ? 0.009 : 0.0019))),
    );
    action(() => {
      nav.beginGesture(true);
      zoomAt(factor, { x: event.clientX - box.left, y: event.clientY - box.top });
    });
  }

  function resize() {
    const box = canvas.getBoundingClientRect();
    if (box.width <= 0 || box.height <= 0) return;
    width = box.width;
    height = box.height;
    inertia.stop();
    events.onNavigate();
    renderer.setSize(width, height, false);
    overlay.resize(width, height, ratio);
    nav.resize(width, height);
    objects.resize(height, camera.lens.fov);
    invalidate();
  }

  function contextLost() {
    stopTravel();
    if (frame !== null) cancelAnimationFrame(frame);
    frame = null;
    events.onUnavailable();
  }

  canvas.addEventListener("webglcontextlost", contextLost);
  canvas.addEventListener("wheel", wheel, { passive: false });
  window.addEventListener("blur", stopTravel);
  document.addEventListener("visibilitychange", invalidate);
  const observer = new ResizeObserver(resize);
  observer.observe(canvas);
  const themeChanged = () => {
    palette = readPalette(canvas);
    objects.setPalette(palette);
    invalidate();
  };
  const themes = new MutationObserver(themeChanged);
  themes.observe(document.documentElement, {
    attributes: true,
    attributeFilter: ["data-theme", "data-colorway", "data-cover-palette", "style"],
  });
  const scheme = window.matchMedia("(prefers-color-scheme: dark)");
  scheme.addEventListener("change", themeChanged);
  objects.setPalette(palette);
  resize();

  return {
    zoomBy: (factor: number) => action(() => nav.zoomBy(factor)),
    reset: () => action(() => nav.reset()),
    locate: (id: string) => action(() => nav.locate(id)),
    back: () => action(() => nav.back()),
    togglePilot: (id?: string) => action(() => nav.togglePilot(id)),
    startPilot: (mode: PilotMode, id?: string) => action(() => nav.startPilot(mode, id)),
    interrupt: () => action(() => nav.interrupt()),
    beginGesture: () => action(() => nav.beginGesture()),
    drag(dx: number, dy: number, spin: boolean) {
      if (selecting) return;
      if (motion) inertia.sample(dx, dy, spin, performance.now());
      move(dx, dy, spin);
      invalidate();
    },
    endDrag() {
      if (!motion || selecting || heldKeys.size) return;
      inertia.release(performance.now());
      if (inertia.active) schedule();
    },
    pinch(from: Spot, to: Spot, factor: number) {
      if (selecting) return;
      zoomAt(factor, from);
      camera.pan(to.x - from.x, to.y - from.y);
      invalidate();
    },
    setPoints(points: MapPoint[]) {
      const catalog = new GalaxyCatalog(points);
      nav.setCatalog(catalog);
      objects.setStars(catalog);
      invalidate();
    },
    configure(next: GalaxyContent) {
      content = next;
      objects.configure(next);
      nav.setPlayback(next.nowPlayingId, next.playing);
      invalidate();
    },
    setMotion(animate: boolean) {
      motion = animate;
      if (!animate) inertia.stop();
      nav.setMotion(animate);
      invalidate();
    },
    setSelecting(active: boolean) {
      if (active) {
        stopTravel();
        nav.interrupt();
        events.onNavigate();
      }
      selecting = active;
      invalidate();
    },
    startTravel(code: string) {
      const axes = TRAVEL_KEYS[code];
      if (selecting || !axes) return false;
      if (!heldKeys.has(code)) {
        if (!heldKeys.size) {
          inertia.stop();
          nav.beginGesture();
          events.onNavigate();
          travelAt = performance.now();
          travel.set(...axes);
          translate(0.04);
        }
        heldKeys.set(code, axes);
        invalidate();
      }
      return true;
    },
    stopTravelKey(code: string) {
      heldKeys.delete(code);
    },
    stopTravel,
    key(key: string, shift: boolean, repeat: boolean) {
      if (selecting) return false;
      const arrow = ARROW_PAN[key];
      if (arrow) {
        action(() => {
          if (!repeat) nav.beginGesture();
          const [x, y] = arrow;
          if (shift) move(x * 0.5, y * 0.5, true);
          else camera.pan(x, -y);
        });
      } else if (key === "0") action(() => nav.reset());
      else if (key === "+" || key === "=") action(() => nav.zoomBy(1.4));
      else if (key === "-") action(() => nav.zoomBy(1 / 1.4));
      else return false;
      return true;
    },
    project(spot: Spot) {
      return camera.project()(galaxyPosition(spot));
    },
    pick,
    preview: overlay.preview,
    hover: (at: Spot) => (nav.flight || heldKeys.size || inertia.active ? null : pick(at)),
    lasso(polygon: Spot[]) {
      return lassoGalaxyPoints(nav.catalog.stars, camera.project(), polygon).map(
        ({ point }) => point,
      );
    },
    dispose() {
      disposed = true;
      observer.disconnect();
      themes.disconnect();
      scheme.removeEventListener("change", themeChanged);
      if (frame !== null) cancelAnimationFrame(frame);
      objects.dispose();
      renderer.dispose();
      canvas.removeEventListener("webglcontextlost", contextLost);
      canvas.removeEventListener("wheel", wheel);
      window.removeEventListener("blur", stopTravel);
      document.removeEventListener("visibilitychange", invalidate);
    },
  };
}

export type GalaxyScene = ReturnType<typeof createGalaxyScene>;
