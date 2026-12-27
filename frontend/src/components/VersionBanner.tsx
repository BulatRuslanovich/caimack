// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { usePageVisible } from "@/lib/useMotionVisibility";
import { onlineManager, useQuery } from "@tanstack/react-query";
import { TriangleAlert, X } from "lucide-react";
import { useState, useSyncExternalStore } from "react";
import { useT } from "@/contexts/I18nContext";
import { useDesktopOffline } from "@/desktop/api";
import { BACKGROUND_REFRESH_MS, queries } from "@/lib/queries";
import { Button } from "./ui/button";

const subscribeToOnline = (listener: () => void) => onlineManager.subscribe(listener);

export function VersionBanner() {
  const offline = useDesktopOffline();
  const online = useSyncExternalStore(
    subscribeToOnline,
    () => onlineManager.isOnline() && navigator.onLine,
    () => true,
  );
  const client = process.env.APP_VERSION;
  const [dismissedVersion, setDismissedVersion] = useState<string | null>();

  if (!client || offline || !online) return null;

  return (
    <ConnectedVersionBanner
      client={client}
      dismissedVersion={dismissedVersion}
      onDismiss={setDismissedVersion}
    />
  );
}

function ConnectedVersionBanner({
  client,
  dismissedVersion,
  onDismiss,
}: {
  client: string;
  dismissedVersion: string | null | undefined;
  onDismiss: (version: string | null) => void;
}) {
  const t = useT();
  const { data, isFetchedAfterMount, isSuccess, failureCount } = useQuery({
    ...queries.config(),
    staleTime: 0,
    refetchInterval: usePageVisible() ? BACKGROUND_REFRESH_MS : false,
    refetchOnWindowFocus: "always",
  });
  const server = data?.version?.trim() || null;
  if (
    !isFetchedAfterMount ||
    !isSuccess ||
    !data ||
    failureCount > 0 ||
    server === client ||
    server === dismissedVersion
  )
    return null;

  return (
    <div className="version-banner sticky top-0 z-20 mx-4 mt-2 flex items-start gap-2.5 rounded-lg border border-warning/20 bg-[color-mix(in_oklab,var(--warning)_8%,var(--popover))] px-3 py-2.5 max-md:[#content:has([data-playlist-mobile-header])_&]:static md:mx-6">
      <TriangleAlert aria-hidden="true" size={18} className="mt-px shrink-0 text-warning" />
      <div role="status" className="min-w-0 flex-1 space-y-0.5 wrap-anywhere">
        <p className="text-sm font-semibold text-warning">
          {t(server ? "version.mismatchTitle" : "version.unknownServerTitle")}
        </p>
        <p className="text-xs text-muted-foreground">
          {server
            ? t("version.mismatch", { client, server })
            : t("version.unknownServer", { client })}
        </p>
      </div>
      <Button
        variant="ghost"
        size="icon"
        className="shrink-0 self-center"
        aria-label={t("action.close")}
        onClick={() => onDismiss(server)}
      >
        <X aria-hidden="true" size={18} />
      </Button>
    </div>
  );
}
