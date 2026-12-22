// SPDX-License-Identifier: AGPL-3.0-only

import { Vector3 } from "three";

interface Cluster {
  members: number[];
  centre: Vector3;
  spread: number;
}

function average(positions: Vector3[], members: number[]) {
  const centre = new Vector3();
  for (const i of members) centre.add(positions[i]);
  return centre.divideScalar(members.length);
}

function cluster(positions: Vector3[], members: number[]): Cluster {
  const centre = average(positions, members);
  let spread = 0;
  for (const i of members) spread += positions[i].distanceToSquared(centre);
  return { members, centre, spread };
}

// Bisecting k-means on the 3D projection of the audio-neighbour graph.
// Starting with the widest group avoids hard-coded locations and random colour shifts.
export function soundClusters(positions: Vector3[], limit: number) {
  if (!positions.length) return [];
  const all = positions
    .map((_, i) => i)
    .sort(
      (a, b) =>
        positions[a].x - positions[b].x ||
        positions[a].y - positions[b].y ||
        positions[a].z - positions[b].z,
    );
  const root = cluster(positions, all);
  const groups = [root];
  const farthest = (members: number[], origin: Vector3) =>
    members.reduce((best, i) =>
      positions[i].distanceToSquared(origin) > positions[best].distanceToSquared(origin) ? i : best,
    );
  // Stop early for a small library or well-separated islands of similar tracks.
  const max = Math.min(limit, Math.ceil(Math.cbrt(all.length)));
  while (groups.length < max) {
    const split = groups.reduce((a, b) => (a.spread >= b.spread ? a : b));
    if (split.spread <= 1e-12 || groups.reduce((sum, g) => sum + g.spread, 0) <= root.spread * 0.16)
      break;
    const { members } = split;
    let a = positions[farthest(members, split.centre)];
    let b = positions[farthest(members, a)];
    const left: number[] = [];
    const right: number[] = [];
    for (let pass = 0; pass < 10; pass++) {
      left.length = right.length = 0;
      for (const i of members) {
        const side =
          positions[i].distanceToSquared(a) <= positions[i].distanceToSquared(b) ? left : right;
        side.push(i);
      }
      if (!left.length || !right.length) break;
      const nextA = average(positions, left);
      const nextB = average(positions, right);
      if (nextA.equals(a) && nextB.equals(b)) break;
      a = nextA;
      b = nextB;
    }
    if (!left.length || !right.length) break;
    groups.splice(groups.indexOf(split), 1, cluster(positions, left), cluster(positions, right));
  }
  // Give adjacent regions predictable colours even when their popularity changes.
  return groups.sort(
    (a, b) => a.centre.x - b.centre.x || a.centre.y - b.centre.y || a.centre.z - b.centre.z,
  );
}
