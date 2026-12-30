// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import type { UseQueryResult } from "@tanstack/react-query";
import type { ReactNode } from "react";
import { useT } from "@/contexts/I18nContext";
import { Button } from "./ui/button";
import { EmptyState } from "./EmptyState";

export function LoadError({ message, onRetry }: { message: string; onRetry?: () => void }) {
  const t = useT();

  return (
    <div
      role="alert"
      className="flex flex-wrap items-center gap-3 rounded-sm border-l-2 border-destructive bg-destructive/10 px-5 py-3"
    >
      <p className="min-w-0 flex-[1_1_12rem] wrap-anywhere">{message}</p>
      {onRetry && (
        <Button variant="secondary" size="sm" className="pointer-coarse:min-h-11" onClick={onRetry}>
          {t("action.tryAgain")}
        </Button>
      )}
    </div>
  );
}

export function RefreshError({ onRetry }: { onRetry: () => void }) {
  const t = useT();
  return <LoadError message={t("error.refresh")} onRetry={onRetry} />;
}

const SKELETON_ROWS = 6;

interface EmptyCopy {
  icon?: ReactNode;
  title: string;
  description?: string;
  action?: ReactNode;
}

function looksEmpty(data: unknown): boolean {
  if (Array.isArray(data)) return data.length === 0;

  if (data && typeof data === "object" && "items" in data) {
    const paged = data as { items: unknown[]; total?: number };
    return (paged.total ?? paged.items.length) === 0;
  }

  return false;
}

export function Query<T>({
  result,
  empty,
  isEmpty = looksEmpty,
  skeleton,
  children,
}: {
  result: Pick<UseQueryResult<T>, "data" | "error" | "isPending" | "isPlaceholderData" | "refetch">;
  empty?: EmptyCopy;
  isEmpty?: (data: T) => boolean;
  skeleton?: ReactNode;
  children: (data: T) => ReactNode;
}) {
  const t = useT();
  const { data, error, isPending, isPlaceholderData, refetch } = result;

  if (error && data === undefined) {
    return (
      <LoadError
        message={error instanceof Error ? error.message : t("error.load")}
        onRetry={() => void refetch()}
      />
    );
  }

  if (isPending) {
    return (
      skeleton ?? (
        <div role="status" aria-label={t("common.loading")} className="motion-safe:animate-pulse">
          {Array.from({ length: SKELETON_ROWS }, (_, row) => (
            <div
              key={row}
              aria-hidden="true"
              className="flex items-center gap-3 px-2.5 py-(--library-row-padding) max-md:min-h-14 max-md:gap-2 max-md:px-1"
            >
              <span className="size-(--library-cover-size) shrink-0 rounded-xs bg-card" />
              <span className="flex flex-1 flex-col gap-2">
                <span className="h-3 w-2/5 rounded-sm bg-raised" />
                <span className="h-3 w-1/4 rounded-sm bg-raised" />
              </span>
            </div>
          ))}
        </div>
      )
    );
  }
  if (data === undefined) return null;

  if (empty && isEmpty(data)) {
    return (
      <>
        {error && <RefreshError onRetry={() => void refetch()} />}
        <EmptyState
          icon={empty.icon}
          title={empty.title}
          description={empty.description}
          action={empty.action}
        />
      </>
    );
  }

  return (
    <>
      {error && <RefreshError onRetry={() => void refetch()} />}
      <div
        aria-busy={isPlaceholderData || undefined}
        className="contents aria-busy:[&>*]:opacity-85 [&>*]:transition-opacity [&>*]:duration-200 [&>*]:ease-brand"
      >
        {children(data)}
      </div>
    </>
  );
}
