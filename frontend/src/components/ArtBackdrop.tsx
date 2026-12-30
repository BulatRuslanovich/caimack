// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { createContext, useContext, useMemo, type CSSProperties } from "react";
import { createPortal } from "react-dom";
import type { ArtworkDirection } from "@/lib/playback/useArtworkNavigation";
import { useCoverTone } from "@/lib/useCoverTone";
import { useArtworkTransition } from "@/lib/visuals/useArtworkTransition";
import { backdropPalette } from "@/lib/visuals/backdropPalette";
import {
  PLAYER_BACKDROP,
  backdropRgb,
  playerBackdropSurface,
  type PlayerTone,
} from "@/lib/visuals/playerBackdrop";
import { useArtworkScene } from "./ArtworkScene";

export const HeaderBackdropHost = createContext<HTMLDivElement | null>(null);

function paletteStyle(tone: PlayerTone | null, mode: "stage" | "header" | "player"): CSSProperties {
  if (mode === "player" || mode === "header") {
    const { top, bottom } = playerBackdropSurface(tone);
    const secondary = tone?.secondary ? playerBackdropSurface(tone.secondary).top : bottom;
    return {
      "--art-color": `rgb(${backdropRgb(top).join(" ")})`,
      "--art-bottom": `rgb(${backdropRgb(bottom).join(" ")})`,
      "--art-secondary": `rgb(${backdropRgb(secondary).join(" ")})`,
      "--art-duration": `${PLAYER_BACKDROP.transitionMs}ms`,
    } as CSSProperties;
  }
  const { lightness, chroma, hue } = backdropPalette(tone);
  return {
    "--art-color": `oklch(var(--art-lightness, ${lightness}) ${chroma} ${hue})`,
  } as CSSProperties;
}

export function ArtBackdrop({
  src,
  mode,
  direction = "next",
}: {
  src: string | null;
  mode: "stage" | "header" | "player";
  direction?: ArtworkDirection;
}) {
  const host = useContext(HeaderBackdropHost);
  if (src === null && mode === "header") return null;
  const backdrop = <CoverBackdrop src={src} mode={mode} direction={direction} />;
  return host && mode === "header" ? createPortal(backdrop, host) : backdrop;
}

export function PlayerBackdrop() {
  const scene = useArtworkScene();
  return <BackdropLayers {...scene} mode="player" />;
}

function CoverBackdrop({
  src,
  mode,
  direction,
}: {
  src: string | null;
  mode: "stage" | "header" | "player";
  direction: ArtworkDirection;
}) {
  const tone = useCoverTone(src, mode === "stage" ? "backdrop" : "player");
  const scene = useArtworkTransition({ key: src ?? "neutral", item: src, src, tone, direction });
  return <BackdropLayers {...scene} mode={mode} />;
}

function BackdropLayers({
  current,
  previous,
  direction,
  onAnimationEnd,
  mode,
}: Pick<
  ReturnType<typeof useArtworkTransition<unknown>>,
  "current" | "previous" | "direction" | "onAnimationEnd"
> & { mode: "stage" | "header" | "player" }) {
  const currentStyle = useMemo(() => paletteStyle(current.tone, mode), [current.tone, mode]);
  const previousStyle = useMemo(
    () => paletteStyle(previous?.tone ?? null, mode),
    [previous?.tone, mode],
  );
  return (
    <div
      aria-hidden="true"
      className="art-backdrop"
      data-mode={mode}
      data-direction={direction}
      style={currentStyle}
    >
      {previous && (
        <div
          key={previous.key}
          className="art-backdrop-palette"
          data-state="leaving"
          style={previousStyle}
        />
      )}
      <div
        key={current.key}
        className="art-backdrop-palette"
        data-state={previous ? "entering" : "settled"}
        style={currentStyle}
        onAnimationEnd={onAnimationEnd}
      />
      {mode !== "player" && <div className="art-backdrop-grain" />}
    </div>
  );
}
