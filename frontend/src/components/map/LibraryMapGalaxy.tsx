// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { Button } from "@/components/ui/button";
import { useT } from "@/contexts/I18nContext";
import type { Spot } from "@/lib/libraryMap";
import { useMotionVisibility } from "@/lib/useMotionVisibility";
import { MoveIcon, OrbitIcon, Undo2Icon } from "lucide-react";
import { useImperativeHandle, useLayoutEffect, useRef, useState } from "react";
import { createGalaxyScene, type GalaxyScene, type GalaxyViewState } from "./galaxyScene";
import { GalaxyPilot } from "./GalaxyPilot";
import type { MapSurfaceProps } from "./LibraryMapCanvas";
import { CARD_WIDTH_PX, MapTrackCard, MapTrackPanel, type MapCard } from "./MapTrackCard";
import { useGalaxyGestures } from "./useGalaxyGestures";

export function LibraryMapGalaxy(props: MapSurfaceProps & { onUnavailable: () => void }) {
  const { onUnavailable, onSelect, onPlay, onRadio, selecting, layers, controllerRef } = props;
  const { points, labels, highlightGenre, nowPlayingId, playing, route, path, selectedIds } = props;
  const t = useT();
  const { reduced } = useMotionVisibility();
  const motion = layers.has("motion") && !reduced;
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const overlayRef = useRef<HTMLCanvasElement>(null);
  const minimapRef = useRef<HTMLCanvasElement>(null);
  const labelRef = useRef<HTMLDivElement>(null);
  const cardRef = useRef<HTMLDivElement>(null);
  const zoomRef = useRef<HTMLSpanElement>(null);
  const sceneRef = useRef<GalaxyScene | null>(null);
  const latest = useRef(props);
  const preview = useRef<{ id: string; timer: ReturnType<typeof setTimeout> } | null>(null);
  const [hovered, setHovered] = useState<MapCard | null>(null);
  const [pickedId, setPickedId] = useState<string | null>(null);
  const [raised, setRaised] = useState(false);
  const [spin, setSpin] = useState(false);
  const [view, setView] = useState<GalaxyViewState>({
    canGoBack: false,
    pilot: "off",
    mode: nowPlayingId ? "follow" : "explore",
    anchorId: null,
    zoom: 1,
  });
  const active = view.pilot === "active";

  useLayoutEffect(() => {
    latest.current = props;
  });

  function hidePreview() {
    clearTimeout(preview.current?.timer);
    preview.current = null;
    setHovered(null);
  }

  useLayoutEffect(() => {
    const canvas = canvasRef.current;
    const overlay = overlayRef.current;
    const minimap = minimapRef.current;
    if (!canvas || !overlay || !minimap) return;

    let scene: GalaxyScene;
    let previous: GalaxyViewState | undefined;
    try {
      scene = createGalaxyScene(canvas, overlay, minimap, {
        onUnavailable,
        onNavigate: hidePreview,
        onView: (next) => {
          if (
            previous?.canGoBack !== next.canGoBack ||
            previous.pilot !== next.pilot ||
            previous.mode !== next.mode ||
            previous.anchorId !== next.anchorId
          )
            setView(next);
          const scale = zoomRef.current;
          if (scale && previous?.zoom !== next.zoom) {
            const value = Number(next.zoom.toFixed(next.zoom < 0.1 ? 2 : 1)) + "×";
            if (scale.textContent !== value) scale.textContent = value;
          }
          previous = next;
          const label = labelRef.current;
          const point = latest.current.labels[0];
          const spot = point && scene.project(point);
          if (label) {
            label.hidden = !spot;
            if (spot) {
              label.style.left = `${spot.x}px`;
              label.style.top = `${spot.y}px`;
            }
          }
        },
      });
    } catch {
      onUnavailable();
      return;
    }
    sceneRef.current = scene;
    return () => {
      clearTimeout(preview.current?.timer);
      scene.dispose();
      sceneRef.current = null;
    };
  }, [onUnavailable]);

  useLayoutEffect(() => {
    sceneRef.current?.setPoints(points);
  }, [points, onUnavailable]);

  useLayoutEffect(() => {
    sceneRef.current?.configure({
      highlightGenre,
      nowPlayingId,
      playing,
      route,
      path,
      layers,
      selectedIds,
      pickedId: selecting ? null : pickedId,
    });
  }, [
    points,
    highlightGenre,
    nowPlayingId,
    playing,
    route,
    path,
    layers,
    selectedIds,
    selecting,
    pickedId,
    onUnavailable,
  ]);

  useLayoutEffect(() => {
    sceneRef.current?.setSelecting(selecting);
  }, [selecting, onUnavailable]);

  useLayoutEffect(() => {
    sceneRef.current?.setMotion(motion);
  }, [motion, onUnavailable]);

  useImperativeHandle(
    controllerRef,
    () => ({
      zoomBy: (factor) => sceneRef.current?.zoomBy(factor),
      reset: () => {
        setPickedId(null);
        sceneRef.current?.reset();
      },
      locate: (id) => {
        setPickedId(null);
        sceneRef.current?.locate(id);
      },
    }),
    [],
  );

  useLayoutEffect(() => {
    if (hovered && cardRef.current) sceneRef.current?.preview(cardRef.current, hovered.at);
  }, [hovered, pickedId, layers, selectedIds, highlightGenre]);

  function onHover(at: Spot | null) {
    const hit = at && !active && sceneRef.current?.hover(at);
    if (!hit || hit.star.point.id === pickedId) {
      hidePreview();
      return;
    }
    const point = hit.star.point;
    if (point.id === preview.current?.id) return;
    hidePreview();
    preview.current = {
      id: point.id,
      timer: setTimeout(
        () =>
          setHovered({
            point,
            at: hit.at,
            flip: hit.at.x > (canvasRef.current?.clientWidth ?? 0) - CARD_WIDTH_PX,
          }),
        180,
      ),
    };
  }

  const { outline, onPointerDown, onPointerMove, finishPointer, cancelLasso } = useGalaxyGestures({
    sceneRef,
    pickedId,
    selecting,
    spin,
    onSelect,
    onHover,
    onPick: (id, at) => {
      // Leave space for a second tap on stars near the lower edge.
      const canvas = canvasRef.current;
      setRaised(!!at && !!canvas && at.x < 400 && at.y > canvas.clientHeight * 0.55);
      setPickedId(id);
    },
  });
  const picked = !selecting && pickedId ? points.find((point) => point.id === pickedId) : undefined;
  const genreLabel = labels[0];

  return (
    <div className="library-map-surface galaxy-map-surface absolute inset-0 overflow-hidden">
      <canvas
        ref={canvasRef}
        tabIndex={0}
        role="img"
        aria-label={t("map.region", { count: points.length })}
        aria-describedby="galaxy-controls"
        className={`absolute inset-0 h-full w-full touch-none outline-none focus-visible:ring-2 focus-visible:ring-ring/40 ${
          selecting
            ? "cursor-crosshair"
            : hovered
              ? "cursor-pointer"
              : "cursor-grab active:cursor-grabbing"
        }`}
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={finishPointer}
        onPointerCancel={(event) => finishPointer(event, true)}
        onLostPointerCapture={(event) => finishPointer(event, true)}
        onPointerLeave={hidePreview}
        onContextMenu={(event) => event.preventDefault()}
        onBlur={() => sceneRef.current?.stopTravel()}
        onKeyUp={(event) => sceneRef.current?.stopTravelKey(event.code)}
        onKeyDown={(event) => {
          if (event.key === "Escape") {
            hidePreview();
            setPickedId(null);
            if (selecting) {
              cancelLasso();
              onSelect([]);
            } else sceneRef.current?.interrupt();
            return;
          }
          if (event.ctrlKey || event.metaKey || event.altKey || selecting) return;
          if (event.code === "KeyF") {
            const id = picked?.id ?? hovered?.point.id ?? view.anchorId ?? nowPlayingId;
            if (id && !event.repeat) sceneRef.current?.locate(id);
            event.preventDefault();
          } else if (
            sceneRef.current?.startTravel(event.code) ||
            sceneRef.current?.key(event.key, event.shiftKey, event.repeat)
          ) {
            if (event.key === "0") setPickedId(null);
            event.preventDefault();
          }
        }}
      />
      <canvas
        className="pointer-events-none absolute inset-0 h-full w-full"
        aria-hidden="true"
        ref={overlayRef}
      />
      <p id="galaxy-controls" className="sr-only">
        {t("map.galaxyControls")}
      </p>
      <button
        type="button"
        className="galaxy-minimap"
        aria-label={t("map.miniHome")}
        title={t("map.miniHome")}
        onClick={() => {
          setPickedId(null);
          sceneRef.current?.reset();
          canvasRef.current?.focus({ preventScroll: true });
        }}
      >
        <canvas aria-hidden="true" ref={minimapRef} />
      </button>
      {genreLabel && (
        <div ref={labelRef} hidden className="galaxy-genre-label">
          {genreLabel.text}
        </div>
      )}
      <div className="galaxy-controls" hidden={selecting}>
        <div className="galaxy-drag" role="group" aria-label={t("map.drag")}>
          {([false, true] as const).map((rotate) => {
            const Icon = rotate ? OrbitIcon : MoveIcon;
            const label = rotate ? t("map.rotate") : t("map.pan");
            return (
              <Button
                key={label}
                variant="ghost"
                size="auto"
                aria-label={label}
                title={rotate ? t("map.rotateHint") : t("map.panHint")}
                aria-pressed={spin === rotate}
                onClick={() => {
                  sceneRef.current?.interrupt();
                  setSpin(rotate);
                }}
              >
                <Icon size={16} />
                <span>{label}</span>
              </Button>
            );
          })}
        </div>
        <Button
          className="galaxy-back"
          size="auto"
          title={t("map.back")}
          aria-label={t("map.back")}
          disabled={!view.canGoBack}
          onClick={() => {
            setPickedId(null);
            sceneRef.current?.back();
          }}
        >
          <Undo2Icon size={17} />
        </Button>
        <GalaxyPilot
          pilot={view.pilot}
          mode={view.mode}
          motion={motion}
          onToggle={() => {
            sceneRef.current?.togglePilot(picked?.id);
            setPickedId(null);
          }}
          onStart={(mode) => {
            sceneRef.current?.startPilot(mode, picked?.id);
            setPickedId(null);
          }}
        />
      </div>
      <div
        className="galaxy-scale"
        aria-hidden="true"
        hidden={!!picked || selecting || !!selectedIds}
      >
        <span ref={zoomRef} />
      </div>
      {outline && (
        <svg className="pointer-events-none absolute inset-0 size-full" aria-hidden="true">
          <path className="galaxy-lasso" d={outline} />
        </svg>
      )}
      {picked && (
        <MapTrackPanel
          point={picked}
          raised={raised || Boolean(selectedIds)}
          onPlay={onPlay}
          onRadio={onRadio}
          onFocusPoint={(point) => sceneRef.current?.locate(point.id)}
          onClose={() => {
            setPickedId(null);
            canvasRef.current?.focus({ preventScroll: true });
          }}
        />
      )}
      {hovered && !selecting && <MapTrackCard ref={cardRef} card={hovered} />}
    </div>
  );
}
