// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQuery } from "@tanstack/react-query";
import { TriangleAlert } from "lucide-react";
import { useT } from "@/contexts/I18nContext";
import { useDesktopOffline } from "@/desktop/api";
import { queries } from "@/lib/queries";

export function VersionBanner() {
  const t = useT();
  const offline = useDesktopOffline();
  const { data } = useQuery({
    ...queries.config(),
    enabled: !offline,
    staleTime: 0,
    refetchOnWindowFocus: "always",
  });
  const client = process.env.APP_VERSION;
  const server = data?.version?.trim();
  if (offline || !client || !data || server === client) return null;

  return (
    <div
      role="status"
      className="version-banner sticky top-0 z-20 mx-4 mt-2 flex items-start gap-2.5 rounded-lg border border-warning/20 bg-[color-mix(in_oklab,var(--warning)_8%,var(--popover))] px-3 py-2.5 max-md:[#content:has([data-playlist-mobile-header])_&]:static md:mx-6"
    >
      <TriangleAlert aria-hidden="true" size={18} className="mt-px shrink-0 text-warning" />
      <div className="min-w-0 space-y-0.5 wrap-anywhere">
        <p className="text-sm font-semibold text-warning">
          {t(server ? "version.mismatchTitle" : "version.unknownServerTitle")}
        </p>
        <p className="text-xs text-muted-foreground">
          {server
            ? t("version.mismatch", { client, server })
            : t("version.unknownServer", { client })}
        </p>
      </div>
    </div>
  );
}
