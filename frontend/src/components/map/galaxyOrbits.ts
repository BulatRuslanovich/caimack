// SPDX-License-Identifier: AGPL-3.0-only

import { rgba, type Rgb } from "@/lib/cssColor";
import { easeInOut, type Spot } from "@/lib/libraryMap";
import { Vector3 } from "three";
import { coverTile } from "./covers";
import { flightPoint } from "./galaxyCamera";
import type { GalaxyStar } from "./galaxyCatalog";
import type { ProjectedPoint } from "./galaxyMath";

type Project = (position: Vector3) => ProjectedPoint | null;
export interface Satellite {
  star: GalaxyStar;
  at: ProjectedPoint;
}
interface Orbit extends Satellite {
  path: ProjectedPoint[];
}

const STEPS = 64;
const MAX_ORBITS = 3;
const NORMALS = [
  new Vector3(0.35, 0.87, 0.65),
  new Vector3(-0.4, 0.75, 0.78),
  new Vector3(0.1, 0.8, 0.4),
];
export const MARKER_RADIUS = 12;

function planeFor(id: string) {
  // The backend can reorder the catalogue when a track is added.
  let hash = 0;
  for (let i = 0; i < id.length; i++) hash = (Math.imul(hash, 31) + id.charCodeAt(i)) >>> 0;
  return NORMALS[hash % NORMALS.length];
}

function separated(at: Spot, others: readonly Satellite[], focus?: Spot | null) {
  if (focus && Math.hypot(at.x - focus.x, at.y - focus.y) < 38) return false;
  return others.every(({ at: p }) => Math.hypot(p.x - at.x, p.y - at.y) >= 44);
}

/** Project a real circle in the plane containing the centre and the neighbouring song.
 * The first sample is the song itself. A clipped or edge-on circle has no useful orbit. */
function circle(
  centre: Vector3,
  star: GalaxyStar,
  at: ProjectedPoint,
  plane: Vector3,
  project: Project,
) {
  const radius = star.position.clone().sub(centre);
  const tangent = new Vector3().crossVectors(plane, radius).setLength(radius.length());
  const path = [at];
  const sample = new Vector3();
  for (let i = 1; i < STEPS; i++) {
    const angle = (i / STEPS) * 2 * Math.PI;
    sample
      .copy(centre)
      .addScaledVector(radius, Math.cos(angle))
      .addScaledVector(tangent, Math.sin(angle));
    const point = project(sample);
    if (!point) return null;
    path.push(point);
  }
  const opposite = path[STEPS / 2];
  const side = path[STEPS / 4];
  const dx = opposite.x - at.x;
  const dy = opposite.y - at.y;
  const area = Math.abs(dx * (side.y - at.y) - dy * (side.x - at.x));
  return area > Math.hypot(dx, dy) * 10 ? path : null;
}

export function visibleOrbits(
  centre: Vector3,
  neighbours: readonly GalaxyStar[],
  project: Project,
  visible: (at: Spot) => boolean,
): Orbit[] {
  const origin = project(centre);
  if (!origin || !visible(origin)) return [];
  const orbits: Orbit[] = [];
  let minRadius = 0;
  for (const star of neighbours) {
    const radius = star.position.distanceTo(centre);
    if (radius <= minRadius) continue;
    const at = project(star.position);
    if (!at || !visible(at) || !separated(at, orbits, origin)) continue;
    const path = circle(centre, star, at, planeFor(star.point.id), project);
    if (!path) continue;
    orbits.push({ star, at, path });
    minRadius = radius * 1.36;
    if (orbits.length === MAX_ORBITS) break;
  }
  return orbits;
}

/** Pick the songs once per focus. A hidden planet keeps its place until it reappears. */
export class OrbitGroup {
  private centre?: string;
  private readonly songs = new Set<string>();

  clear() {
    this.songs.clear();
  }

  project(
    focus: GalaxyStar,
    candidates: GalaxyStar[],
    project: Project,
    visible: (at: Spot) => boolean,
  ) {
    if (this.centre !== focus.point.id) {
      this.centre = focus.point.id;
      this.clear();
    }
    if (this.songs.size) {
      const members = candidates.filter(({ point }) => this.songs.has(point.id));
      if (members.length === this.songs.size)
        return visibleOrbits(focus.position, members, project, visible);
      this.clear();
    }
    const orbits = visibleOrbits(focus.position, candidates, project, visible);
    for (const { star } of orbits) this.songs.add(star.point.id);
    return orbits;
  }
}

/** Keep artwork available when zooming freely or when orbit lines are switched off. */
export function visibleCovers(
  candidates: readonly GalaxyStar[],
  project: Project,
  visible: (at: Spot) => boolean,
  focus?: Spot | null,
): Satellite[] {
  const covers: Satellite[] = [];
  for (const star of candidates) {
    if (!star.point.hasCover) continue;
    const at = project(star.position);
    if (!at || !visible(at) || !separated(at, covers, focus)) continue;
    covers.push({ star, at });
    if (covers.length === 6) break;
  }
  return covers;
}

export function drawOrbits(
  context: CanvasRenderingContext2D,
  orbits: Orbit[],
  light: boolean,
  covers: boolean,
  invalidate: () => void,
) {
  context.save();
  context.lineWidth = 1.15;
  for (const {
    path,
    star,
    at: { x, y },
  } of orbits) {
    // A brighter arc by the marker makes intersecting orbits easier to follow.
    const opposite = path[STEPS / 2];
    const span = Math.hypot(opposite.x - x, opposite.y - y);
    const glow = context.createRadialGradient(x, y, 0, x, y, span);
    const tint: Rgb = light ? [45, 76, 151] : star.tint;
    glow.addColorStop(0, rgba(tint, 1));
    glow.addColorStop(0.42, rgba(tint, 0.52));
    glow.addColorStop(1, rgba(tint, 0.23));
    context.strokeStyle = glow;
    context.beginPath();
    context.moveTo(path[0].x, path[0].y);
    for (let i = 1; i < path.length; i++) context.lineTo(path[i].x, path[i].y);
    context.closePath();
    context.stroke();
  }
  // Paint markers last so no line can obscure its track, even while artwork loads.
  for (const {
    star,
    at: { x, y },
  } of orbits) {
    const image = covers && star.point.hasCover && coverTile(star.point, invalidate);
    const r = image ? MARKER_RADIUS : 8;
    context.beginPath();
    context.arc(x, y, r, 0, 2 * Math.PI);
    const planet = context.createRadialGradient(x - r * 0.35, y - r * 0.35, 0, x, y, r);
    planet.addColorStop(0, "#fff");
    planet.addColorStop(0.55, rgba(star.tint, 1));
    planet.addColorStop(1, "#24325b");
    context.fillStyle = planet;
    context.shadowBlur = 12;
    context.shadowColor = rgba(star.tint, 0.95);
    context.fill();
    context.shadowBlur = 0;
    if (image) context.drawImage(image, x - r, y - r, 2 * r, 2 * r);
    context.strokeStyle = light ? "#354478" : "#e5f4ff";
    context.stroke();
    context.beginPath();
    context.arc(x, y, r + 3, 0, 2 * Math.PI);
    context.strokeStyle = light ? "rgba(45,76,151,.55)" : rgba(star.tint, 0.76);
    context.stroke();
  }
  context.restore();
}

export function drawFlightTrail(
  context: CanvasRenderingContext2D,
  from: Vector3,
  to: Vector3,
  share: number,
  project: Project,
  colour: Rgb,
) {
  if (from.distanceToSquared(to) < 0.0001) return;
  const sample = new Vector3();
  context.save();
  context.fillStyle = rgba(colour, 1);
  context.shadowColor = rgba(colour, 1);
  context.shadowBlur = 8;
  const progress = easeInOut(share);
  for (let i = 0; i < 48; i++) {
    const t = progress - i * 0.005;
    if (t < 0) break;
    const p = project(flightPoint(from, to, t, sample));
    if (!p) continue;
    const intensity = 1 - i / 48;
    context.globalAlpha = intensity * Math.min(1, share * 6, (1 - share) * 6);
    context.beginPath();
    context.arc(p.x, p.y, i ? 0.6 + intensity * 1.25 : 3.2, 0, 2 * Math.PI);
    context.fill();
  }
  context.restore();
}
