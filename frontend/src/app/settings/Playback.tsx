// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useId } from "react";
import { CROSSFADE_CHOICES } from "@/lib/playback/crossfade";
import {
  EQ_STEP_DB,
  EQ_RESERVE_MAX_DB,
  EQ_LIMIT_DB,
  EQ_PRESETS,
  type EqualizerPreset,
  useEqualizer,
} from "@/lib/playback/equalizer";
import { EqualizerGraph } from "./EqualizerGraph";
import { SettingHelp } from "./SettingHelp";
import { Switch } from "@/components/ui/switch";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";
import { QualityChoice } from "./QualityChoice";
import { useSettings } from "@/lib/useSettings";
import { useI18n, useT } from "@/contexts/I18nContext";
import { usePlayer } from "@/contexts/PlayerContext";
import { Choice, Panel } from "./Panel";
import { PlaybackDevices } from "@/components/PlaybackDevices";
import { useConnect } from "@/lib/playback/useConnectPlayback";

export function Playback() {
  const t = useT();
  const settings = useSettings();
  const connect = useConnect();
  const supportsCrossfade =
    !connect.selectedId ||
    connect.devices.find((device) => device.id === connect.selectedId)?.kind !== "android";
  const {
    crossfade,
    setCrossfade,
    smartTransitions,
    setSmartTransitions,
    normalizeVolume,
    setNormalizeVolume,
  } = usePlayer();

  return (
    <Panel title={t("settings.playback")}>
      <div className="settings-choice">
        <span className="font-medium">{t("connect.title")}</span>
        <PlaybackDevices
          variant="secondary"
          className="settings-device-trigger min-h-11 min-w-0 justify-self-start px-4 text-sm"
        />
      </div>
      <QualityChoice
        quality={settings.quality}
        onChange={(quality) => settings.update({ quality })}
      />

      {supportsCrossfade && (
        <Choice
          legend={
            <SettingHelp hint={t("settings.help.crossfade")}>{t("settings.crossfade")}</SettingHelp>
          }
          value={String(crossfade)}
          onChange={(seconds) => setCrossfade(Number(seconds))}
          options={CROSSFADE_CHOICES.map((seconds) => ({
            value: String(seconds),
            label: seconds
              ? t("settings.crossfadeSeconds", { seconds })
              : t("settings.crossfadeOff"),
          }))}
        />
      )}

      <label className="flex cursor-pointer items-start gap-3">
        <Switch
          checked={smartTransitions}
          onCheckedChange={setSmartTransitions}
          className="mt-0.5"
        />
        <span className="flex flex-col gap-0.5">
          <span className="font-medium">
            <SettingHelp hint={t("settings.help.smartTransitions")}>
              {t("settings.smartTransitions")}
            </SettingHelp>
          </span>
        </span>
      </label>

      <label className="flex cursor-pointer items-start gap-3">
        <Switch checked={normalizeVolume} onCheckedChange={setNormalizeVolume} className="mt-0.5" />
        <span className="flex flex-col gap-0.5">
          <span className="font-medium">
            <SettingHelp hint={t("settings.help.normalizeVolume")}>
              {t("settings.normalizeVolume")}
            </SettingHelp>
          </span>
        </span>
      </label>

      <Equalizer local={!connect.selectedId} />
    </Panel>
  );
}

function Equalizer({ local }: { local: boolean }) {
  const { locale, t } = useI18n();
  const eq = useEqualizer();
  const presetId = useId();

  if (!eq.supported) return null;

  const format = new Intl.NumberFormat(locale, {
    maximumFractionDigits: 1,
    signDisplay: "exceptZero",
  });
  const decibels = (gain: number) => t("settings.equalizerDb", { value: format.format(gain) });

  return (
    <div className="flex flex-col gap-4">
      <label className="flex cursor-pointer items-start gap-3">
        <Switch checked={eq.enabled} onCheckedChange={eq.setEnabled} className="mt-0.5" />
        <span className="flex flex-col gap-0.5">
          <span className="font-medium">
            <SettingHelp hint={t("settings.help.equalizer")}>{t("settings.equalizer")}</SettingHelp>
          </span>
        </span>
      </label>

      {eq.enabled && (
        <>
          <div className="flex flex-col gap-2">
            <label htmlFor={presetId} className="font-semibold">
              {t("settings.equalizerPreset")}
            </label>
            <Select
              value={eq.preset ?? ""}
              onValueChange={(preset) => eq.applyPreset(preset as EqualizerPreset)}
            >
              <SelectTrigger id={presetId} className="w-full sm:w-64">
                <SelectValue placeholder={t("settings.equalizerCustom")} />
              </SelectTrigger>
              <SelectContent>
                {(Object.keys(EQ_PRESETS) as EqualizerPreset[]).map((preset) => (
                  <SelectItem key={preset} value={preset}>
                    {t(`settings.equalizerPreset.${preset}`)}
                  </SelectItem>
                ))}
              </SelectContent>
            </Select>
          </div>

          <EqualizerGraph eq={eq} decibels={decibels} local={local} />
          <p className="text-xs text-muted-foreground">{t("settings.equalizerControls")}</p>
          <div className="flex flex-col gap-4 rounded-md border border-border p-4">
            <label className="flex flex-col gap-3">
              <span className="flex items-center justify-between gap-3 font-medium">
                {t("settings.equalizerPreamp")}
                <span className="text-sm text-primary tabular-nums">{decibels(eq.preampDb)}</span>
              </span>
              <input
                type="range"
                min={-EQ_LIMIT_DB}
                max={EQ_LIMIT_DB}
                step={EQ_STEP_DB}
                value={eq.preampDb}
                aria-label={t("settings.equalizerPreamp")}
                aria-valuetext={decibels(eq.preampDb)}
                onChange={(event) => eq.setPreamp(Number(event.target.value))}
                className="h-6 w-full cursor-pointer accent-primary"
              />
            </label>
            <label className="flex cursor-pointer items-start gap-3">
              <Switch
                checked={eq.autoHeadroom}
                onCheckedChange={eq.setAutoHeadroom}
                className="mt-0.5"
              />
              <span className="flex flex-col gap-1">
                <span className="font-medium">{t("settings.equalizerAutoHeadroom")}</span>
                <span className="text-sm text-muted-foreground">
                  {t("settings.equalizerHeadroomHint")}
                </span>
              </span>
            </label>
            {eq.autoHeadroom && (
              <label className="flex flex-col gap-2">
                <span className="flex justify-between gap-2 text-sm">
                  <span>{t("settings.equalizerReserve")}</span>
                  <span className="tabular-nums">
                    {t("settings.equalizerDb", { value: eq.reserveDb.toLocaleString(locale) })}
                  </span>
                </span>
                <input
                  type="range"
                  min={0}
                  max={EQ_RESERVE_MAX_DB}
                  step={EQ_STEP_DB}
                  value={eq.reserveDb}
                  aria-label={t("settings.equalizerReserve")}
                  className="h-6 w-full cursor-pointer accent-primary"
                  onChange={(event) => eq.setReserve(Number(event.target.value))}
                />
              </label>
            )}
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="text-sm text-muted-foreground tabular-nums">
                <p>{t("settings.equalizerPeak", { value: decibels(eq.response.peakDb) })}</p>
                <p>{t("settings.equalizerOutput", { value: decibels(eq.effectivePreampDb) })}</p>
                {eq.overloadRisk && (
                  <p role="status" className="mt-1 text-destructive">
                    {t("settings.equalizerRisk")}
                  </p>
                )}
              </div>
              <button
                type="button"
                onClick={eq.reset}
                className="rounded-sm px-3 py-2 text-sm font-medium text-primary hover:bg-primary-soft focus-visible:outline-2 focus-visible:outline-ring"
              >
                {t("settings.equalizerReset")}
              </button>
            </div>
          </div>
        </>
      )}
    </div>
  );
}
