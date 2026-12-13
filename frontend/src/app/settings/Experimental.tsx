// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { Switch } from "@/components/ui/switch";
import { useT } from "@/contexts/I18nContext";
import { isDesktop } from "@/desktop/runtime";
import { WinterSettings } from "./WinterSettings";
import { Panel } from "./Panel";
import { useSetAudiobookExperiment } from "@/lib/audiobookExperiment";
import { useBookLibrary } from "@/contexts/AudiobookContext";

import { useSettings } from "@/lib/useSettings";

export function Experimental({ showAudiobooks }: { showAudiobooks: boolean }) {
  const t = useT();
  return (
    <Panel title={t("settings.experimental")}>
      {!isDesktop && <WinterSettings />}
      {showAudiobooks && <AudiobookSetting />}
      <AutoTransferSetting />
    </Panel>
  );
}

function AudiobookSetting() {
  const t = useT();
  const { enabled, experimentReady, scope } = useBookLibrary();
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
