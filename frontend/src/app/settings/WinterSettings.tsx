// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { Switch } from "@/components/ui/switch";
import { useT } from "@/contexts/I18nContext";
import {
  setNewYearMode,
  setWinter,
  setWinterColorway,
  useColorway,
  useNewYearMode,
  useTheme,
  useWinter,
} from "@/lib/theme";
import { NEW_YEAR_COLORWAY, NEW_YEAR_MODES } from "@/lib/themeScript";
import { effects, levels, preset } from "@/lib/winter";
import { ColorwaySwatch } from "./ThemeSwatch";
import { Choice } from "./Panel";
import { SettingHelp } from "./SettingHelp";

export function WinterSettings() {
  const t = useT();
  const mode = useNewYearMode();
  const winter = useWinter();
  const palette = useTheme();
  const winterColorway = useColorway() === NEW_YEAR_COLORWAY;
  return (
    <>
      <Choice
        legend={
          <SettingHelp hint={t("settings.newYear.hint")}>{t("settings.newYear")}</SettingHelp>
        }
        value={mode}
        onChange={setNewYearMode}
        options={NEW_YEAR_MODES.map((value) => ({ value, label: t(`settings.newYear.${value}`) }))}
      />
      {(mode !== "off" || winterColorway) && (
        <label className="flex cursor-pointer items-center gap-3">
          <Switch checked={winterColorway} onCheckedChange={setWinterColorway} />
          <span className="flex items-center gap-3 font-medium">
            <span className="h-10 w-20 shrink-0 overflow-hidden">
              <span className="block w-32 origin-top-left scale-[0.625]">
                <ColorwaySwatch colorway={NEW_YEAR_COLORWAY} palette={palette} />
              </span>
            </span>
            {t("settings.newYear.palette")}
          </span>
        </label>
      )}
      {mode !== "off" && (
        <>
          <Choice
            legend={t("settings.newYear.intensity")}
            value={winter.level}
            onChange={(level) => setWinter(preset(level))}
            options={levels.map((value) => ({ value, label: t(`settings.newYear.${value}`) }))}
          />
          <div className="grid gap-x-8 gap-y-1 sm:grid-cols-2">
            {effects.map((key) => (
              <label key={key} className="flex min-h-11 cursor-pointer items-center gap-3">
                <Switch
                  checked={winter[key]}
                  onCheckedChange={(checked) => setWinter({ ...winter, [key]: checked })}
                />
                <span>{t(`settings.newYear.${key}`)}</span>
              </label>
            ))}
          </div>
        </>
      )}
    </>
  );
}
