// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { useT } from "@/contexts/I18nContext";
import {
  CheckIcon,
  ChevronDownIcon,
  CompassIcon,
  Music2Icon,
  NavigationIcon,
  PauseIcon,
} from "lucide-react";
import type { Pilot, PilotMode } from "./galaxyNavigation";

export function GalaxyPilot({
  pilot,
  mode,
  motion,
  onToggle,
  onStart,
}: {
  pilot: Pilot;
  mode: PilotMode;
  motion: boolean;
  onToggle: () => void;
  onStart: (mode: PilotMode) => void;
}) {
  const t = useT();
  const running = pilot === "active" || pilot === "waiting";
  const disabled = !motion && mode === "explore";
  const modes = [
    { id: "follow", name: t("map.followMode"), hint: t("map.follow"), icon: Music2Icon },
    {
      id: "explore",
      name: t("map.exploreMode"),
      hint: motion ? t("map.tour") : t("map.pilotMotion"),
      icon: CompassIcon,
    },
  ] as const;
  const current = modes[mode === "follow" ? 0 : 1];
  const action = running
    ? t("map.pausePilot")
    : pilot === "paused"
      ? t("map.resumePilot")
      : t("map.pilot");
  const caption = pilot === "waiting" ? t("map.waiting") : running ? current.name : action;

  return (
    <div className="galaxy-pilot-group" role="group" aria-label={t("map.pilot")}>
      <Button
        className="galaxy-pilot"
        size="auto"
        variant="ghost"
        aria-pressed={running}
        disabled={disabled}
        title={pilot === "waiting" ? t("map.offMap") : running ? action : current.hint}
        aria-label={action}
        onClick={onToggle}
      >
        {running ? <PauseIcon size={16} /> : <NavigationIcon size={16} />}
        <span aria-live="polite">{caption}</span>
      </Button>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button
            className="galaxy-pilot-modes"
            size="auto"
            variant="ghost"
            aria-label={t("map.pilotModes")}
            title={t("map.pilotModes")}
          >
            <ChevronDownIcon size={16} />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent
          className="w-72 max-w-[calc(100vw-1.5rem)] p-1.5"
          align="end"
          aria-label={t("map.pilotModes")}
        >
          {modes.map(({ id, name, hint, icon: Icon }) => (
            <DropdownMenuItem
              key={id}
              disabled={id === "explore" && !motion}
              onSelect={() => onStart(id)}
              className="gap-3 px-3 py-2.5"
            >
              <Icon size={17} className="shrink-0" />
              <span className="min-w-0 flex-1">
                <span className="block font-medium">{name}</span>
                <span className="mt-0.5 block text-xs whitespace-normal text-muted-foreground">
                  {hint}
                </span>
              </span>
              {mode === id && pilot !== "off" && <CheckIcon size={15} />}
            </DropdownMenuItem>
          ))}
        </DropdownMenuContent>
      </DropdownMenu>
    </div>
  );
}
