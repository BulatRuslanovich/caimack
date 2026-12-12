// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import type { ReactNode } from "react";
import { cn } from "@/lib/cn";
import { displayTitleClass } from "@/lib/format";
import { ArtBackdrop } from "./ArtBackdrop";
import { isDesktop } from "@/desktop/runtime";

export function DetailHeader({
  kind,
  title,
  byline,
  art,
  facts = [],
  description,
  actions,
  trailingActions,
  round = false,
  record = false,
  backdrop = null,
}: {
  kind: string;
  title: string;
  byline?: ReactNode;
  art: ReactNode;
  facts?: ReactNode[];
  description?: ReactNode;
  actions?: ReactNode;
  trailingActions?: ReactNode;
  round?: boolean;
  record?: boolean;
  backdrop?: string | null;
}) {
  const shown = facts.filter((fact) => fact !== null && fact !== undefined && fact !== false);

  return (
    <header
      data-detail-backdrop={backdrop ? "" : undefined}
      className="detail-header grid min-w-0 grid-cols-[auto_minmax(0,1fr)] items-center gap-8 pt-2 max-sm:grid-cols-1 max-sm:gap-5"
    >
      <ArtBackdrop src={backdrop} mode="header" />

      <div
        className={cn(
          "grid size-(--art) max-sm:justify-self-center shrink-0 place-items-center overflow-hidden rounded-xs bg-accent text-faint shadow-art",
          round && "rounded-full shadow-none",
          record && "mr-[calc(var(--art)*0.3)] overflow-visible bg-transparent shadow-none",
        )}
      >
        {art}
      </div>

      <div className="flex min-w-0 flex-col gap-3">
        <div className="flex min-w-0 flex-col gap-1.5">
          <p className="mb-1 text-(length:--label-size) font-bold tracking-widest uppercase">
            {kind}
          </p>
          <h1
            className={cn(
              displayTitleClass(title),
              "text-balance wrap-anywhere max-md:text-[clamp(1.75rem,7.7vw,2rem)] max-md:leading-tight",
            )}
          >
            {title}
          </h1>
          {byline && <p className="text-lg leading-tight font-semibold wrap-anywhere">{byline}</p>}
        </div>
        {description && (
          <p className="max-w-[62ch] text-muted-foreground max-md:text-sm">{description}</p>
        )}
        {shown.length > 0 && (
          <p className="flex flex-wrap gap-x-3 gap-y-1 text-sm text-muted-foreground">
            {shown.map((fact, index) => (
              <span
                key={index}
                className="min-w-0 wrap-anywhere not-first:before:mr-3 not-first:before:content-['·']"
              >
                {fact}
              </span>
            ))}
          </p>
        )}
        {isDesktop && trailingActions ? (
          <div className="mt-2 flex flex-wrap items-center justify-between gap-x-5 gap-y-2.5">
            <div className="flex flex-wrap items-center gap-2.5">{actions}</div>
            <div className="ml-auto flex items-center gap-1">{trailingActions}</div>
          </div>
        ) : (
          (actions || trailingActions) && (
            <div className="mt-2 flex flex-wrap items-center gap-2.5 max-sm:gap-2 max-sm:[&_button]:px-3">
              {actions}
              {trailingActions}
            </div>
          )
        )}
      </div>
    </header>
  );
}
