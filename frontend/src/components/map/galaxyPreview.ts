// SPDX-License-Identifier: AGPL-3.0-only

import type { Spot } from "@/lib/libraryMap";

type Size = { width: number; height: number };
type Box = { left: number; top: number; right: number; bottom: number };

export function controlBounds(canvas: HTMLCanvasElement) {
  const { x, y, width, height } = canvas.getBoundingClientRect();
  const controls = canvas
    .closest(".map-workspace")
    ?.querySelectorAll(
      ".map-tools, .map-track-panel, .map-selection, .galaxy-controls > *, .galaxy-scale, .galaxy-genre-label, .galaxy-minimap",
    );
  const boxes: Box[] = [];
  for (const element of controls ?? []) {
    const r = element.getBoundingClientRect();
    if (r.width)
      boxes.push({ left: r.left - x, right: r.right - x, top: r.top - y, bottom: r.bottom - y });
  }
  return { width, height, boxes };
}

export function markerVisibility(canvas: HTMLCanvasElement) {
  const { width, height, boxes } = controlBounds(canvas);
  const margin = 17;
  return ({ x, y }: Spot) =>
    x >= margin &&
    x <= width - margin &&
    y >= margin &&
    y <= height - margin &&
    !boxes.some(
      (r) =>
        x >= r.left - margin &&
        x <= r.right + margin &&
        y >= r.top - margin &&
        y <= r.bottom + margin,
    );
}

// The closest free rectangle touches either an obstacle or the preferred position.
// Check those edges instead of nudging the card across the map pixel by pixel.
export function previewPosition(
  bounds: Size & { boxes: Box[] },
  card: Size,
  at: Spot,
  markers: Spot[],
): Spot | null {
  const padding = 8;
  const obstacles = [
    ...bounds.boxes.map((r) => ({
      left: r.left - 4,
      right: r.right + 4,
      top: r.top - 4,
      bottom: r.bottom + 4,
    })),
    ...[at, ...markers].map(({ x, y }) => ({
      left: x - 21,
      right: x + 21,
      top: y - 21,
      bottom: y + 21,
    })),
  ];
  const { width: w, height: h } = card;
  const xs = [padding, bounds.width - padding - w, at.x - w / 2];
  const ys = [padding, bounds.height - padding - h, at.y - h / 2];
  for (const r of obstacles) {
    xs.push(r.right, r.left - w);
    ys.push(r.bottom, r.top - h);
  }
  let best: Spot | null = null;
  let distance = Infinity;
  for (const x of xs) {
    if (x < padding || x + w > bounds.width - padding) continue;
    for (const y of ys) {
      if (y < padding || y + h > bounds.height - padding) continue;
      if (obstacles.some((r) => x < r.right && x + w > r.left && y < r.bottom && y + h > r.top))
        continue;
      const score = (x + w / 2 - at.x) ** 2 + (y + h / 2 - at.y) ** 2;
      if (score < distance) {
        best = { x, y };
        distance = score;
      }
    }
  }
  return best;
}

export function placePreview(
  canvas: HTMLCanvasElement,
  card: HTMLElement,
  at: Spot,
  markers: Spot[],
) {
  const bounds = controlBounds(canvas);
  for (const compact of [false, true]) {
    card.toggleAttribute("data-compact", compact);
    const position = previewPosition(bounds, card.getBoundingClientRect(), at, markers);
    if (!position) continue;
    card.style.left = position.x + "px";
    card.style.top = position.y + "px";
    card.style.visibility = "visible";
    return;
  }
  card.style.visibility = "hidden";
}
