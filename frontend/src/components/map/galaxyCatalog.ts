// SPDX-License-Identifier: AGPL-3.0-only

import type { Rgb } from "@/lib/cssColor";
import { SpatialIndex } from "@/lib/spatialIndex";
import type { MapPoint } from "@/lib/types";
import { Box3, Vector3 } from "three";
import { soundClusters } from "./galaxyClusters";
import { galaxyPosition } from "./galaxyMath";

const TINTS: Rgb[] = [
  [80, 215, 228],
  [180, 145, 255],
  [105, 154, 255],
  [220, 135, 250],
  [137, 186, 255],
  [182, 161, 255],
  [255, 159, 185],
  [111, 201, 255],
  [255, 181, 110],
];

export interface GalaxyStar {
  index: number;
  point: MapPoint;
  position: Vector3;
  tint: Rgb;
  beacon: boolean;
}

export class GalaxyCatalog {
  readonly positions: Vector3[];
  readonly centre: Vector3;
  readonly spatial: SpatialIndex;
  readonly stars: GalaxyStar[];
  readonly byId: Map<string, GalaxyStar>;
  readonly stops: GalaxyStar[];

  constructor(points: MapPoint[]) {
    this.positions = points.map(galaxyPosition);
    this.spatial = new SpatialIndex(this.positions);
    this.centre = new Box3().setFromPoints(this.positions).getCenter(new Vector3());
    const groups = soundClusters(this.positions, TINTS.length);
    this.stars = new Array(points.length);
    const order = new Float64Array(points.length);
    groups.forEach(({ members, centre }, group) => {
      const tint = TINTS[Math.round((group * (TINTS.length - 1)) / Math.max(1, groups.length - 1))];
      members.sort(
        (a, b) =>
          this.positions[a].distanceToSquared(centre) -
            this.positions[b].distanceToSquared(centre) || points[a].id.localeCompare(points[b].id),
      );
      members.forEach((index, rank) => {
        this.stars[index] = {
          index,
          point: points[index],
          position: this.positions[index],
          tint,
          beacon: rank === 0,
        };
        // Interleave regions in proportion to their size, visiting every song once.
        order[index] = (rank + group / groups.length) / members.length;
      });
    });
    this.byId = new Map(this.stars.map((star) => [star.point.id, star]));
    this.stops = [...this.stars].sort(
      (a, b) => order[a.index] - order[b.index] || a.point.id.localeCompare(b.point.id),
    );
  }

  neighbourhood(star: GalaxyStar) {
    const neighbours = this.spatial
      .nearest(star.position, 32, { exclude: star.index })
      .filter(({ distanceSquared }) => distanceSquared > 1e-10);
    const tenth = neighbours[Math.min(neighbours.length - 1, 9)];
    return {
      radius: tenth ? Math.sqrt(tenth.distanceSquared) : 0.03,
      stars: neighbours.map(({ index }) => this.stars[index]),
    };
  }
}
