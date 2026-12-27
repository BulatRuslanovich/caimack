// SPDX-License-Identifier: AGPL-3.0-only

import { rgba, type Rgb } from "@/lib/cssColor";
import { easeInOut, type Spot } from "@/lib/libraryMap";
import { Vector3 } from "three";
import { createCoverTiles } from "./covers";
import { flightPoint } from "./galaxyCamera";
import type { GalaxyStar } from "./galaxyCatalog";
import type { GalaxyNavigation } from "./galaxyNavigation";
import type { GalaxyContent } from "./galaxyObjects";
import type { ProjectedPoint } from "./galaxyMath";
import { markerVisibility, placePreview } from "./galaxyPreview";

interface CoverMarker {
  star: GalaxyStar;
  at: ProjectedPoint;
}

const MARKER_RADIUS = 12;

function drawFlightTrail(
  context: CanvasRenderingContext2D,
  from: Vector3,
  to: Vector3,
  share: number,
  project: (position: Vector3) => ProjectedPoint | null,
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

export function createGalaxyOverlay(canvas: HTMLCanvasElement, invalidate: () => void) {
  const context = canvas.getContext("2d")!;
  const covers = createCoverTiles(invalidate);
  let markers: CoverMarker[] = [];
  let centre: Spot | null = null;

  return {
    dispose: covers.dispose,
    preview(card: HTMLElement, at: Spot) {
      const spots: Spot[] = markers.map((marker) => marker.at);
      if (centre) spots.push(centre);
      placePreview(canvas, card, at, spots);
    },
    resize(width: number, height: number, ratio: number) {
      canvas.width = Math.round(width * ratio);
      canvas.height = Math.round(height * ratio);
      context.setTransform(ratio, 0, 0, ratio, 0, 0);
    },
    hit(at: Spot, touch: boolean) {
      return markers.find(({ at: p }) => Math.hypot(p.x - at.x, p.y - at.y) <= (touch ? 22 : 15));
    },
    draw(
      nav: GalaxyNavigation,
      content: GalaxyContent,
      light: boolean,
      now: number,
      selecting: boolean,
    ) {
      context.clearRect(0, 0, canvas.width, canvas.height);
      markers = [];
      centre = null;
      if (selecting) return;
      const { camera, flight } = nav;
      const project = camera.project();
      if (flight?.curved && content.layers.has("route")) {
        drawFlightTrail(
          context,
          flight.from.target,
          flight.to.target,
          Math.max(0, (now - flight.start) / flight.duration),
          project,
          light ? [26, 89, 187] : [144, 231, 255],
        );
      }

      const picked = content.pickedId && nav.catalog.byId.get(content.pickedId);
      const playing = content.nowPlayingId && nav.catalog.byId.get(content.nowPlayingId);
      const focus = picked || nav.anchor || playing;
      const origin = focus ? project(focus.position) : null;
      centre = origin;
      if (origin && focus !== picked && focus !== playing) {
        context.beginPath();
        context.arc(origin.x, origin.y, 14, 0, 2 * Math.PI);
        context.strokeStyle = light ? "#304d85" : "#b5ebff";
        context.lineWidth = 1.4;
        context.stroke();
      }
      if (flight || (origin?.depth ?? camera.distance) > 0.65) return;
      if (!content.layers.has("covers")) return;

      const visible = markerVisibility(canvas);
      const candidates: CoverMarker[] = [];
      for (const { index } of nav.catalog.spatial.nearest(camera.target, 32)) {
        const star = nav.catalog.stars[index];
        const { point } = star;
        if (
          !point.hasCover ||
          (content.highlightGenre && point.genre !== content.highlightGenre) ||
          (content.selectedIds && !content.selectedIds.has(point.id))
        )
          continue;
        const at = project(star.position);
        if (!at || !visible(at)) continue;
        if (origin && Math.hypot(at.x - origin.x, at.y - origin.y) < 38) continue;
        if (candidates.some(({ at: p }) => Math.hypot(p.x - at.x, p.y - at.y) < 44)) continue;
        candidates.push({ star, at });
        if (candidates.length === 6) break;
      }
      for (const marker of candidates) {
        const image = covers.get(marker.star.point);
        if (!image) continue;
        const { at } = marker;
        const r = MARKER_RADIUS;
        context.drawImage(image, at.x - r, at.y - r, 2 * r, 2 * r);
        markers.push(marker);
      }
    },
  };
}
