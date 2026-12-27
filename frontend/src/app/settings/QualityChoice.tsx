// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { LockIcon, LockOpenIcon } from "lucide-react";
import { qualityOptions } from "@/components/qualityOptions";
import { Button } from "@/components/ui/button";
import { useT } from "@/contexts/I18nContext";
import { cn } from "@/lib/cn";
import { setAutoQuality, useAutoQuality } from "@/lib/playback/autoQuality";
import type { AudioQuality } from "@/lib/types";
import { Choice } from "./Panel";
import { SettingHelp } from "./SettingHelp";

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
      options={qualityOptions(t)}
      trailing={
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
      }
    />
  );
}
