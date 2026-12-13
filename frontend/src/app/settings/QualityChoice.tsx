// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { LockIcon, LockOpenIcon } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useT } from "@/contexts/I18nContext";
import { cn } from "@/lib/cn";
import { setAutoQuality, useAutoQuality } from "@/lib/playback/autoQuality";
import type { AudioQuality } from "@/lib/types";
import { Choice } from "./Panel";
import { SettingHelp } from "./SettingHelp";

const QUALITIES: { quality: AudioQuality; bitrateKbps: number | null }[] = [
  { quality: "Low", bitrateKbps: 64 },
  { quality: "Normal", bitrateKbps: 128 },
  { quality: "Original", bitrateKbps: null },
];

export function QualityChoice({
  quality,
  onChange,
}: {
  quality: AudioQuality;
  onChange: (quality: AudioQuality) => void;
}) {
  const t = useT();
  const autoQuality = useAutoQuality();
  const Icon = autoQuality ? LockOpenIcon : LockIcon;
  return (
    <Choice
      legend={
        <SettingHelp hint={t(autoQuality ? "settings.help.quality" : "settings.help.fixedQuality")}>
          {t("settings.quality")}
        </SettingHelp>
      }
      value={quality}
      onChange={onChange}
      options={QUALITIES.map(({ quality, bitrateKbps }) => ({
        value: quality,
        label: t(`settings.quality.${quality}`),
        hint: bitrateKbps
          ? t("settings.qualityBitrate", { bitrate: bitrateKbps })
          : t("settings.qualityOriginal"),
      }))}
      trailing={
        <span className="flex w-11 shrink-0 justify-center">
          {quality === "Original" && (
            <Button
              variant="ghost"
              size="icon-lg"
              aria-label={t("settings.fixedQuality")}
              aria-pressed={!autoQuality}
              title={t(autoQuality ? "settings.lockQuality" : "settings.unlockQuality")}
              onClick={() => setAutoQuality(!autoQuality)}
              className={cn(!autoQuality && "bg-primary-soft text-primary")}
            >
              <Icon size={20} aria-hidden="true" />
            </Button>
          )}
        </span>
      }
    />
  );
}
