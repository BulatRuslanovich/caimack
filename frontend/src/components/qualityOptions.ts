// SPDX-License-Identifier: AGPL-3.0-only

import { AudioLinesIcon, Volume1Icon, Volume2Icon } from "lucide-react";
import type { useT } from "@/contexts/I18nContext";

const QUALITIES = [
  { value: "Low", bitrate: 64, icon: Volume1Icon },
  { value: "Normal", bitrate: 128, icon: Volume2Icon },
  { value: "Original", bitrate: null, icon: AudioLinesIcon },
] as const;

export function qualityOptions(t: ReturnType<typeof useT>) {
  return QUALITIES.map(({ value, bitrate, icon }) => ({
    value,
    icon,
    label: t(`settings.quality.${value}`),
    hint: bitrate ? t("settings.qualityBitrate", { bitrate }) : t("settings.qualityOriginal"),
  }));
}
