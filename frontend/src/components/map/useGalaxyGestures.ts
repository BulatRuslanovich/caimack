// SPDX-License-Identifier: AGPL-3.0-only

import type { Spot } from "@/lib/libraryMap";
import type { MapPoint } from "@/lib/types";
import { useRef, useState, type PointerEvent, type RefObject } from "react";
import { isGalaxyDoubleTap, type GalaxyTap } from "./galaxyMath";
import type { GalaxyScene } from "./galaxyScene";

type Pointer = PointerEvent<HTMLCanvasElement>;
const DRAG_THRESHOLD = 5;

function local(event: Pointer): Spot {
  const box = event.currentTarget.getBoundingClientRect();
  return { x: event.clientX - box.left, y: event.clientY - box.top };
}

function pair(pointers: Map<number, Spot>) {
  const [a, b] = pointers.values();
  return {
    x: (a.x + b.x) / 2,
    y: (a.y + b.y) / 2,
    distance: Math.max(1, Math.hypot(a.x - b.x, a.y - b.y)),
  };
}

export function useGalaxyGestures({
  sceneRef,
  pickedId,
  selecting,
  spin,
  onSelect,
  onHover,
  onPick,
}: {
  sceneRef: RefObject<GalaxyScene | null>;
  pickedId: string | null;
  selecting: boolean;
  spin: boolean;
  onSelect: (points: MapPoint[]) => void;
  onHover: (at: Spot | null) => void;
  onPick: (id: string | null, at?: Spot) => void;
}) {
  const lasso = useRef<{ pointer: number; polygon: Spot[] } | null>(null);
  const [outline, setOutline] = useState("");
  const pointers = useRef(new Map<number, Spot>());
  const gesture = useRef<{ rotate: boolean; tap: boolean; moving: boolean; multi: boolean } | null>(
    null,
  );
  const lastTap = useRef<GalaxyTap | null>(null);

  function onPointerDown(event: Pointer) {
    const canvas = event.currentTarget;
    canvas.focus({ preventScroll: true });
    const at = local(event);
    onHover(null);
    if (selecting) {
      lastTap.current = null;
      if (lasso.current || event.button !== 0) return;
      canvas.setPointerCapture(event.pointerId);
      lasso.current = { pointer: event.pointerId, polygon: [at] };
      return;
    }
    if (pointers.current.size >= 2 || (event.button !== 0 && event.button !== 2)) return;
    canvas.setPointerCapture(event.pointerId);
    sceneRef.current?.interrupt();
    pointers.current.set(event.pointerId, at);
    if (gesture.current) {
      gesture.current.tap = false;
      gesture.current.multi = true;
    } else {
      const alternate = event.button === 2 || event.shiftKey || event.ctrlKey || event.metaKey;
      gesture.current = { rotate: spin || alternate, tap: !alternate, moving: false, multi: false };
    }
  }

  function onPointerMove(event: Pointer) {
    const at = local(event);
    const drawing = lasso.current;
    if (drawing) {
      if (drawing.pointer !== event.pointerId) return;
      const last = drawing.polygon.at(-1)!;
      if (Math.hypot(at.x - last.x, at.y - last.y) >= DRAG_THRESHOLD) {
        drawing.polygon.push(at);
        setOutline(`M${drawing.polygon.map(({ x, y }) => `${x},${y}`).join(" L")} Z`);
      }
      return;
    }
    if (selecting) return;
    const active = gesture.current;
    if (!active) {
      if (event.pointerType === "mouse") onHover(at);
      return;
    }
    const touches = pointers.current;
    const last = touches.get(event.pointerId);
    if (!last) return;
    const dx = at.x - last.x;
    const dy = at.y - last.y;
    if (!active.moving) {
      if (touches.size === 1 && Math.hypot(dx, dy) < DRAG_THRESHOLD) return;
      active.moving = true;
      active.tap = false;
      lastTap.current = null;
      sceneRef.current?.beginGesture();
    }
    const before = touches.size === 2 ? pair(touches) : null;
    touches.set(event.pointerId, at);
    if (before) {
      const after = pair(touches);
      sceneRef.current?.pinch(before, after, after.distance / before.distance);
    } else {
      sceneRef.current?.drag(dx, dy, active.rotate);
    }
  }

  function cancelLasso() {
    lasso.current = null;
    setOutline("");
  }

  function finishPointer(event: Pointer, cancel = false) {
    const drawing = lasso.current;
    if (drawing?.pointer === event.pointerId) {
      cancelLasso();
      if (selecting && !cancel && drawing.polygon.length >= 3) {
        onPick(null);
        onSelect(sceneRef.current?.lasso(drawing.polygon) ?? []);
      }
      return;
    }
    const active = gesture.current;
    if (!active || !pointers.current.delete(event.pointerId) || pointers.current.size) return;
    gesture.current = null;
    if (active.moving && !active.multi && !cancel && !selecting) sceneRef.current?.endDrag();
    if (cancel || !active.tap || selecting) {
      lastTap.current = null;
      return;
    }
    const at = local(event);
    const touch = event.pointerType === "touch";
    const hit = sceneRef.current?.pick(at, touch);
    const id = hit?.star.point.id ?? null;
    const tap = { ...at, id, touch, time: performance.now() };
    const previous = lastTap.current;
    if (pickedId && previous?.id === pickedId && isGalaxyDoubleTap(previous, tap)) {
      lastTap.current = null;
      sceneRef.current?.locate(pickedId);
    } else {
      lastTap.current = id ? tap : null;
      onPick(id, hit?.at);
    }
  }

  return { outline, onPointerDown, onPointerMove, finishPointer, cancelLasso };
}
