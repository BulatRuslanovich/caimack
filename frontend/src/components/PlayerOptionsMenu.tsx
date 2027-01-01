// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { useState, type ReactNode } from "react";
import { SlidersHorizontalIcon } from "lucide-react";
import { useT } from "@/contexts/I18nContext";
import type { Track } from "@/lib/types";
import { SleepTimerButton } from "./SleepTimerButton";
import { StreamQuality } from "./StreamQuality";
import { Button } from "./ui/button";
import { Sheet, SheetContent, SheetTitle, SheetTrigger } from "./ui/sheet";

export function PlayerOptionsMenu({
  track,
  children,
  onOpenChange,
}: {
  track: Track;
  children?: (close: () => void) => ReactNode;
  onOpenChange?: (open: boolean) => void;
}) {
  const t = useT();
  const [open, setOpen] = useState(false);
  const change = (value: boolean) => {
    setOpen(value);
    onOpenChange?.(value);
  };
  return (
    <Sheet open={open} onOpenChange={change}>
      <SheetTrigger asChild>
        <Button
          variant="ghost"
          size="icon"
          aria-label={t("player.options")}
          title={t("player.options")}
        >
          <SlidersHorizontalIcon size={18} />
        </Button>
      </SheetTrigger>
      <SheetContent
        className="mx-auto max-w-md gap-3 px-5"
        onPointerDownOutside={(event) => {
          // The first outside press belongs to the open timer or quality menu.
          if (event.detail.originalEvent.defaultPrevented) event.preventDefault();
        }}
      >
        <SheetTitle className="text-section font-semibold">{t("player.options")}</SheetTitle>
        <div className="flex min-h-12 items-center justify-between gap-3">
          <span>{t("sleep.label")}</span>
          <SleepTimerButton size="icon-lg" inSheet />
        </div>
        <div className="flex min-h-12 items-center justify-between gap-3">
          <span>{t("settings.quality")}</span>
          <StreamQuality track={track} inSheet />
        </div>
        {children?.(() => change(false))}
        <Button variant="ghost" onClick={() => change(false)}>
          {t("action.close")}
        </Button>
      </SheetContent>
    </Sheet>
  );
}
