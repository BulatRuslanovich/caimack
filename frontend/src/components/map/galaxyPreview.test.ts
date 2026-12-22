// SPDX-License-Identifier: AGPL-3.0-only

import { describe, expect, it } from "vitest";
import { previewPosition } from "./galaxyPreview";

describe("3D map hover cards", () => {
  it("avoids the hovered planet, other neighbours and both mobile toolbars", () => {
    const bounds = {
      width: 390,
      height: 564,
      boxes: [
        { left: 0, top: 0, right: 390, bottom: 60 },
        { left: 12, top: 446, right: 378, bottom: 564 },
      ],
    };
    const at = { x: 240, y: 260 };
    const markers = [
      { x: 195, y: 282 },
      { x: 250, y: 215 },
      { x: 242, y: 170 },
    ];
    const card = { width: 272, height: 66 };
    const pos = previewPosition(bounds, card, at, markers)!;
    expect(pos.x).toBeGreaterThanOrEqual(8);
    expect(pos.x + card.width).toBeLessThan(390);
    expect(pos.y).toBeGreaterThan(60);
    expect(pos.y + card.height).toBeLessThan(446);
    for (const point of [at, ...markers]) {
      expect(point.y + 20 < pos.y || point.y - 20 > pos.y + card.height).toBe(true);
    }
  });

  it("allows a compact fallback and refuses to cover a marker in a tiny window", () => {
    const bounds = { width: 320, height: 125, boxes: [] };
    const at = { x: 160, y: 62 };
    expect(previewPosition(bounds, { width: 272, height: 66 }, at, [])).toBeNull();
    expect(previewPosition(bounds, { width: 125, height: 32 }, at, [])).not.toBeNull();
  });
});
