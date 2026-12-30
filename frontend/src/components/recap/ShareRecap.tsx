// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { DownloadIcon, Share2Icon } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { useT } from "@/contexts/I18nContext";
import { saveFile } from "@/lib/download";
import { SHARE_CARD_SIZES, wrapLines } from "@/lib/shareCard";

interface Poster {
  heading: string;
  year: number;
  month?: number;
  period?: string;
  duration: string;
  durationLabel: string;
  facts: [string, string][];
}

export function ShareRecap({
  heading,
  year,
  month,
  period,
  duration,
  durationLabel,
  facts,
}: Poster) {
  const t = useT();
  const poster = useMemo(
    () => ({ heading, year, month, period, duration, durationLabel, facts }),
    [heading, year, month, period, duration, durationLabel, facts],
  );
  const [result, setResult] = useState<{ poster: Poster; file: File | null } | null>(null);

  useEffect(() => {
    let cancelled = false;
    void renderPoster(poster).then(
      (file) => {
        if (!cancelled) setResult({ poster, file });
      },
      () => {
        if (!cancelled) setResult({ poster, file: null });
      },
    );
    return () => {
      cancelled = true;
    };
  }, [poster]);

  const file = result?.poster === poster ? result.file : null;
  const canShare = file !== null && navigator.canShare?.({ files: [file] });

  async function share() {
    if (!file) return;
    try {
      await navigator.share({ title: heading, files: [file] });
    } catch (error) {
      if (error instanceof DOMException && error.name === "AbortError") return;
      saveFile({ blob: file, fileName: file.name });
    }
  }

  return (
    <>
      <button
        type="button"
        className="recap-action recap-action-outline"
        disabled={!file}
        onClick={() => file && saveFile({ blob: file, fileName: file.name })}
      >
        <DownloadIcon size={17} />
        {t("recap.summary.download")}
      </button>
      {canShare && (
        <button
          type="button"
          className="recap-icon recap-arrow"
          onClick={() => void share()}
          aria-label={t("menu.share")}
          title={t("menu.share")}
        >
          <Share2Icon size={17} />
        </button>
      )}
      {result?.poster === poster && !file && <p role="status">{t("menu.shareFailed")}</p>}
    </>
  );
}

async function renderPoster({
  heading,
  year,
  month,
  period,
  duration,
  durationLabel,
  facts,
}: Poster) {
  await document.fonts.ready;
  const { width, height } = SHARE_CARD_SIZES.story;
  const canvas = document.createElement("canvas");
  canvas.width = width;
  canvas.height = height;
  const context = canvas.getContext("2d");
  if (!context) throw new Error("Canvas unavailable");

  const style = getComputedStyle(document.documentElement);
  const display = style.getPropertyValue("--font-unbounded").trim() || "sans-serif";
  const body = style.getPropertyValue("--font-onest").trim() || "sans-serif";
  const paper = month ? "#ffd2b6" : "#121019";
  const ink = month ? "#362046" : "#faf7ff";
  const inset = 84;
  const maxWidth = width - 2 * inset;

  context.fillStyle = paper;
  context.fillRect(0, 0, width, height);
  context.save();
  context.strokeStyle = ink;
  context.globalAlpha = 0.18;
  context.lineWidth = 2;
  for (let radius = 150; radius <= 660; radius += 18) {
    context.beginPath();
    context.arc(width, height + 40, radius, 0, Math.PI * 2);
    context.stroke();
  }
  context.restore();
  if (period) {
    const chrome = context.createLinearGradient(0, 0, width, 0);
    ["#ffc45c", "#feffd4", "#91ecc4", "#ada2ff"].forEach((color, i) =>
      chrome.addColorStop(i / 3, color),
    );
    context.strokeStyle = chrome;
    context.lineWidth = 19;
    for (let i = 0; i < 5; i++) {
      context.beginPath();
      context.ellipse(
        width * 0.32,
        height + 284,
        920 + i * 70,
        315 + 41 * i,
        -0.22,
        0,
        Math.PI * 2,
      );
      context.stroke();
    }
    context.fillStyle = chrome;
    context.font = `580 46px ${body}`;
    context.fillText(period, inset, height - 320, maxWidth);
  }
  context.fillStyle = ink;
  context.textBaseline = "top";
  context.font = `600 38px ${body}`;
  context.fillText("Caimack", inset, 95);
  context.textAlign = "right";
  context.fillText(String(year), width - inset, 95);
  context.textAlign = "left";

  if (!month) context.fillStyle = "#b0a4ff";
  context.font = `500 96px ${display}`;
  const lines = wrapLines((line) => context.measureText(line).width, heading, maxWidth, 3);
  lines.forEach((line, index) => context.fillText(line, inset, 250 + index * 115, maxWidth));

  context.fillStyle = ink;
  let y = 294 + lines.length * 115;
  for (const [label, value] of [[durationLabel, duration], ...facts]) {
    context.fillRect(inset, y, maxWidth, 2);
    context.font = `500 34px ${body}`;
    context.fillText(label, inset, y + 24, maxWidth);
    context.font = `650 64px ${body}`;
    const valueLines = wrapLines((line) => context.measureText(line).width, value, maxWidth, 2);
    valueLines.forEach((line, index) =>
      context.fillText(line, inset, y + 72 + index * 67, maxWidth),
    );
    y += 108 + valueLines.length * 67;
  }

  const blob = await new Promise<Blob>((resolve, reject) => {
    canvas.toBlob(
      (blob) => (blob ? resolve(blob) : reject(new Error("PNG export failed"))),
      "image/png",
    );
  });
  return new File(
    [blob],
    `caimack-${year}${month ? "-" + String(month).padStart(2, "0") : ""}.png`,
    {
      type: "image/png",
    },
  );
}
