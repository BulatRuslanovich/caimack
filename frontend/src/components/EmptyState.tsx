// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import type { ReactNode } from "react";
import { cn } from "@/lib/cn";

export function EmptyState({
  icon,
  title,
  description,
  action,
  bare = false,
}: {
  icon?: ReactNode;
  title: string;
  description?: string;
  action?: ReactNode;
  bare?: boolean;
}) {
  return (
    <div
      className={cn(
        "empty-state flex flex-col items-center gap-2 px-6 py-10 text-center",
        !bare && "my-auto py-16",
      )}
    >
      {icon && (
        <span aria-hidden="true" className="mb-1 grid size-14 place-items-center text-primary">
          {icon}
        </span>
      )}
      <h3 className="text-heading font-semibold wrap-anywhere">{title}</h3>
      {description && <p className="max-w-md wrap-anywhere text-muted-foreground">{description}</p>}
      {action && <div className="mt-2">{action}</div>}
    </div>
  );
}
