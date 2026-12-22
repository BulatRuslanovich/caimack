// SPDX-License-Identifier: AGPL-3.0-only

import type { Spot } from "@/lib/libraryMap";
import { coverTile } from "./covers";
import type { GalaxyStar } from "./galaxyCatalog";
import type { GalaxyNavigation } from "./galaxyNavigation";
import type { GalaxyContent } from "./galaxyObjects";
import {
  drawFlightTrail,
  drawOrbits,
  MARKER_RADIUS,
  OrbitGroup,
  visibleCovers,
  type Satellite,
} from "./galaxyOrbits";
import { markerVisibility, placePreview } from "./galaxyPreview";

export function createGalaxyOverlay(canvas: HTMLCanvasElement, invalidate: () => void) {
  const context = canvas.getContext("2d")!;
  let satellites: Satellite[] = [];
  let last: GalaxyStar | undefined;
  let neighbours: GalaxyStar[] = [];
  const group = new OrbitGroup();
  let centre: Spot | null = null;
  let genre: string | null = null;
  let selection: GalaxyContent["selectedIds"] = null;

  return {
    preview(card: HTMLElement, at: Spot) {
      const markers: Spot[] = satellites.map((s) => s.at);
      if (centre) markers.push(centre);
      placePreview(canvas, card, at, markers);
    },
    resize(width: number, height: number, ratio: number) {
      canvas.width = Math.round(width * ratio);
      canvas.height = Math.round(height * ratio);
      context.setTransform(ratio, 0, 0, ratio, 0, 0);
    },
    hit(at: Spot, touch: boolean) {
      return satellites.find(
        ({ at: p }) => Math.hypot(p.x - at.x, p.y - at.y) <= (touch ? 22 : 15),
      );
    },
    draw(
      nav: GalaxyNavigation,
      content: GalaxyContent,
      light: boolean,
      now: number,
      selecting: boolean,
    ) {
      context.clearRect(0, 0, canvas.width, canvas.height);
      satellites = [];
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
      const covers = content.layers.has("covers");
      const eligible = ({ point }: GalaxyStar) =>
        (!content.highlightGenre || point.genre === content.highlightGenre) &&
        (!content.selectedIds || content.selectedIds.has(point.id));
      if (focus && origin && content.layers.has("orbits")) {
        if (focus !== last) {
          neighbours = nav.catalog.neighbourhood(focus).stars;
          last = focus;
        }
        if (genre !== content.highlightGenre || selection !== content.selectedIds) {
          group.clear();
          genre = content.highlightGenre;
          selection = content.selectedIds;
        }
        const orbits = group.project(
          focus,
          neighbours.filter(eligible),
          project,
          markerVisibility(canvas),
        );
        drawOrbits(context, orbits, light, covers, invalidate);
        satellites = orbits;
      } else if (covers) {
        const nearby = nav.catalog.spatial
          .nearest(camera.target, 32)
          .map(({ index }) => nav.catalog.stars[index])
          .filter(eligible);
        const tiles = visibleCovers(nearby, project, markerVisibility(canvas), origin);
        for (const tile of tiles) {
          const image = coverTile(tile.star.point, invalidate);
          if (!image) continue;
          const r = MARKER_RADIUS;
          context.drawImage(image, tile.at.x - r, tile.at.y - r, 2 * r, 2 * r);
          satellites.push(tile);
        }
      }
    },
  };
}
