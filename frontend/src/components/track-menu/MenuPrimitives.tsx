// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { cn } from "@/lib/cn";
import { formatArtists } from "@/lib/format";
import type { Track } from "@/lib/types";
import { Slot } from "@radix-ui/react-slot";
import { ChevronDownIcon } from "lucide-react";
import { createContext, type ReactNode, useContext, useRef, useState } from "react";
import { TrackCover } from "../Cover";
import {
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuSub,
  DropdownMenuSubContent,
  DropdownMenuSubTrigger,
} from "../ui/dropdown-menu";
import { SheetContent, SheetTitle } from "../ui/sheet";

export const SheetMenu = createContext<{
  onOpenChange: (open: boolean) => void;
} | null>(null);

const sheetRow = cn(
  "sheet-menu-item hover:no-underline disabled:pointer-events-none disabled:text-faint",
);

export function MenuContent({
  track,
  children,
  initialKeyboardFocus = false,
}: {
  track: Track;
  children: ReactNode;
  initialKeyboardFocus?: boolean;
}) {
  const sheet = useContext(SheetMenu);
  const keyboardFocus = useRef(initialKeyboardFocus);

  if (!sheet)
    return (
      <DropdownMenuContent
        className="w-80 overscroll-contain"
        onFocusCapture={(event) => {
          if (!keyboardFocus.current || event.target !== event.currentTarget) return;
          keyboardFocus.current = false;
          const first = event.currentTarget.querySelector<HTMLElement>(
            '[role="menuitem"]:not([data-disabled])',
          );
          if (first) {
            first.focus();
          }
        }}
      >
        <DropdownMenuLabel className="flex items-center gap-3 p-3">
          <TrackCover track={track} size={44} />
          <span className="flex min-w-0 flex-1 flex-col gap-1">
            <span
              className="line-clamp-2 text-sm leading-snug font-semibold wrap-anywhere text-foreground"
              title={track.title}
            >
              {track.title}
            </span>
            <span className="truncate text-xs font-normal" title={formatArtists(track)}>
              {formatArtists(track)}
            </span>
          </span>
        </DropdownMenuLabel>
        <DropdownMenuSeparator />
        {children}
      </DropdownMenuContent>
    );

  return (
    <SheetContent
      className="overscroll-contain"
      onOpenAutoFocus={(event) => {
        event.preventDefault();
        (event.currentTarget as HTMLElement).focus();
      }}
    >
      <div className="flex shrink-0 items-center gap-3 px-3 pt-1 pb-3">
        <TrackCover track={track} size={52} />
        <span className="flex min-w-0 flex-1 flex-col gap-0.5">
          <SheetTitle className="line-clamp-2 text-base leading-snug font-semibold wrap-anywhere">
            {track.title}
          </SheetTitle>
          <span className="truncate text-sm text-muted-foreground">{formatArtists(track)}</span>
        </span>
      </div>
      <MenuSeparator />
      {children}
    </SheetContent>
  );
}

export function MenuItem({
  onSelect,
  disabled,
  variant,
  asChild,
  children,
}: {
  onSelect?: (event: Event) => void;
  disabled?: boolean;
  variant?: "destructive";
  asChild?: boolean;
  children: ReactNode;
}) {
  const sheet = useContext(SheetMenu);

  if (!sheet) {
    return (
      <DropdownMenuItem onSelect={onSelect} disabled={disabled} variant={variant} asChild={asChild}>
        {children}
      </DropdownMenuItem>
    );
  }

  const run = () => {
    const select = new Event("select", { cancelable: true });
    onSelect?.(select);
    if (!select.defaultPrevented) sheet.onOpenChange(false);
  };

  const className = cn(sheetRow, variant === "destructive" && "text-destructive");

  return asChild ? (
    <Slot className={className} data-variant={variant} onClick={run}>
      {children}
    </Slot>
  ) : (
    <button
      type="button"
      disabled={disabled}
      className={className}
      data-variant={variant}
      onClick={run}
    >
      {children}
    </button>
  );
}

export function MenuSeparator() {
  const sheet = useContext(SheetMenu);

  return sheet ? <div className="floating-separator shrink-0" /> : <DropdownMenuSeparator />;
}

export function MenuSub({ label, children }: { label: ReactNode; children: ReactNode }) {
  const sheet = useContext(SheetMenu);
  const [expanded, setExpanded] = useState(false);

  if (!sheet) {
    return (
      <DropdownMenuSub>
        <DropdownMenuSubTrigger>{label}</DropdownMenuSubTrigger>
        <DropdownMenuSubContent>{children}</DropdownMenuSubContent>
      </DropdownMenuSub>
    );
  }

  return (
    <>
      <button
        type="button"
        aria-expanded={expanded}
        onClick={() => setExpanded((open) => !open)}
        className={sheetRow}
      >
        {label}
        <ChevronDownIcon className={cn("ml-auto text-faint", expanded && "rotate-180")} />
      </button>
      {expanded && <div className="ml-5 flex flex-col border-l border-border pl-2">{children}</div>}
    </>
  );
}
