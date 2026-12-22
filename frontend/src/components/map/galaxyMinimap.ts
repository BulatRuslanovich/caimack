// SPDX-License-Identifier: AGPL-3.0-only

import { rgba } from "@/lib/cssColor";
import { MathUtils, Vector3 } from "three";
import type { GalaxyCamera } from "./galaxyCamera";
import type { GalaxyCatalog } from "./galaxyCatalog";
import { MAP_RIGHT, MAP_UP } from "./galaxyMath";

const WIDTH = 144;
const HEIGHT = 96;
const PADDING = 8;

// A fixed view along the home camera axis keeps the landmarks stationary while orbiting.
export function minimapProjection({ positions, centre }: GalaxyCatalog) {
  const relative = new Vector3();
  let horizontal = 0.06;
  let vertical = 0.06;
  for (const point of positions) {
    relative.subVectors(point, centre);
    horizontal = Math.max(horizontal, Math.abs(relative.dot(MAP_RIGHT)));
    vertical = Math.max(vertical, Math.abs(relative.dot(MAP_UP)));
  }
  const scale = Math.min((WIDTH / 2 - PADDING) / horizontal, (HEIGHT / 2 - PADDING) / vertical);
  return (point: Vector3) => {
    relative.subVectors(point, centre);
    return {
      x: WIDTH / 2 + relative.dot(MAP_RIGHT) * scale,
      y: HEIGHT / 2 - relative.dot(MAP_UP) * scale,
    };
  };
}

// The cross-section of the camera frustum through the point we are looking at.
export function viewFootprint({ lens, target, distance }: GalaxyCamera) {
  const h = distance * Math.tan(MathUtils.degToRad(lens.fov / 2));
  const w = h * lens.aspect;
  return [
    new Vector3(-w, h, 0),
    new Vector3(w, h, 0),
    new Vector3(w, -h, 0),
    new Vector3(-w, -h, 0),
  ].map((corner) => corner.applyQuaternion(lens.quaternion).add(target));
}

function surface(canvas: HTMLCanvasElement) {
  canvas.width = WIDTH * 2;
  canvas.height = HEIGHT * 2;
  const context = canvas.getContext("2d")!;
  context.scale(2, 2);
  return context;
}

function confine({ x, y }: { x: number; y: number }) {
  return { x: MathUtils.clamp(x, 5, WIDTH - 5), y: MathUtils.clamp(y, 5, HEIGHT - 5) };
}

export function createGalaxyMinimap(canvas: HTMLCanvasElement) {
  const button = canvas.parentElement!;
  const context = surface(canvas);
  const background = surface(document.createElement("canvas"));
  let previous: GalaxyCatalog | undefined;
  let previousLight = false;
  let project: ReturnType<typeof minimapProjection>;

  return (catalog: GalaxyCatalog, camera: GalaxyCamera, light: boolean, enabled: boolean) => {
    button.toggleAttribute("data-active", enabled);
    if (!enabled) return;
    if (catalog !== previous || previousLight !== light) {
      previous = catalog;
      previousLight = light;
      project = minimapProjection(catalog);
      background.clearRect(0, 0, WIDTH, HEIGHT);
      for (const { position, tint, beacon } of catalog.stars) {
        const { x, y } = project(position);
        const size = beacon ? 2.4 : 1.15;
        const [r, g, b] = tint;
        background.fillStyle = rgba(light ? [r * 0.6, g * 0.6, b * 0.6] : tint, beacon ? 1 : 0.64);
        background.fillRect(x - size / 2, y - size / 2, size, size);
      }
    }

    context.clearRect(0, 0, WIDTH, HEIGHT);
    context.drawImage(background.canvas, 0, 0, WIDTH, HEIGHT);

    const corners = viewFootprint(camera).map(project);
    context.beginPath();
    for (const corner of corners) context.lineTo(corner.x, corner.y);
    context.closePath();
    context.fillStyle = light ? "rgba(30,96,194,.13)" : "rgba(149,211,255,.15)";
    context.fill();
    context.strokeStyle = light ? "#134999" : "#b7e5ff";
    context.lineWidth = 1.35;
    context.stroke();

    const eye = confine(project(camera.lens.position));
    const at = confine(project(camera.target));
    const dx = at.x - eye.x;
    const dy = at.y - eye.y;
    context.fillStyle = light ? "#103363" : "#fff";
    if (Math.hypot(dx, dy) > 8) {
      context.save();
      context.translate(eye.x, eye.y);
      context.rotate(Math.atan2(dy, dx));
      context.beginPath();
      context.moveTo(5, 0);
      context.lineTo(-4, -3.5);
      context.lineTo(-2, 0);
      context.lineTo(-4, 3.5);
      context.closePath();
      context.fill();
      context.restore();
    }
    context.beginPath();
    context.arc(at.x, at.y, 3.3, 0, Math.PI * 2);
    context.strokeStyle = light ? "#fff" : "#0a1830";
    context.stroke();
    context.fill();
  };
}
