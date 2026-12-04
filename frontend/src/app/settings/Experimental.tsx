// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { Switch } from "@/components/ui/switch";
import { useT } from "@/contexts/I18nContext";
import { isDesktop } from "@/desktop/runtime";
import { setNewYearMode, useNewYearMode } from "@/lib/theme";
import { NEW_YEAR_MODES } from "@/lib/themeScript";
import { Choice, Panel } from "./Panel";
import { SettingHelp } from "./SettingHelp";
import { useSetAudiobookExperiment } from "@/lib/audiobookExperiment";
import { useAudiobooks } from "@/contexts/AudiobookContext";

import { useSettings } from "@/lib/useSettings";

export function Experimental({ showAudiobooks }: { showAudiobooks: boolean }) {
  const t = useT();
  return (
    <Panel title={t("settings.experimental")}>
      {!isDesktop && <NewYearSetting />}
      {showAudiobooks && <AudiobookSetting />}
      <AutoTransferSetting />
    </Panel>
  );
}

function NewYearSetting() {
  const t = useT();
  const mode = useNewYearMode();
  return (
    <Choice
      legend={<SettingHelp hint={t("settings.newYear.hint")}>{t("settings.newYear")}</SettingHelp>}
      value={mode}
      onChange={setNewYearMode}
      options={NEW_YEAR_MODES.map((value) => ({
        value,
        label: t(`settings.newYear.${value}`),
      }))}
    />
  );
}

function AudiobookSetting() {
  const t = useT();
  const { enabled, experimentReady, scope } = useAudiobooks();
  const change = useSetAudiobookExperiment(scope);
  return (
    <label className="flex cursor-pointer items-start gap-3">
      <Switch
        className="mt-0.5"
        checked={enabled}
        disabled={!experimentReady || change.isPending}
        aria-describedby="audiobooks-experiment-hint"
        onCheckedChange={(value) => change.mutate(value)}
      />
      <span className="flex flex-col gap-1">
        <span className="font-medium">{t("nav.audiobooks")}</span>
        <span id="audiobooks-experiment-hint" className="text-sm text-muted-foreground">
          {t("settings.audiobooksHint")}
        </span>
      </span>
    </label>
  );
}

function AutoTransferSetting() {
  const t = useT();
  const settings = useSettings();
  return (
    <label className="flex cursor-pointer items-center gap-3">
      <Switch
        checked={settings.disableAutoTransfer ?? false}
        onCheckedChange={(disableAutoTransfer) => settings.update({ disableAutoTransfer })}
      />
      <span className="font-medium">{t("settings.disableAutoTransfer")}</span>
    </label>
  );
}
