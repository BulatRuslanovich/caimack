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
  if (offline || !client || !data || data.version === client) return null;

  return (
    <p
      role="status"
      className="sticky top-0 z-20 flex items-center gap-2 border-b border-warning/30 bg-popover px-4 py-2.5 text-sm text-warning md:px-6"
    >
      <TriangleAlert aria-hidden="true" size={16} className="shrink-0" />
      {data.version
        ? t("version.mismatch", { client, server: data.version })
        : t("version.unknownServer", { client })}
    </p>
  );
}
