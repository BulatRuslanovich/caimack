// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import dynamic from "next/dynamic";
import type { ComponentType } from "react";
import { useAuth } from "@/contexts/AuthContext";
import { isDesktop } from "@/desktop/runtime";

interface Integration {
  id: string;
  webOnly?: boolean;
  Settings: ComponentType;
  Runtime?: ComponentType;
}

const integrations: readonly Integration[] = [
  {
    id: "yandex",
    Settings: dynamic(() =>
      import("./yandex/Settings").then((module) => module.YandexMusicSettings),
    ),
  },
  {
    id: "vk",
    webOnly: true,
    Settings: dynamic(() => import("./vk/Settings").then((module) => module.VkMusicSettings)),
    Runtime: dynamic(() =>
      import("./vk/MusicBrowserRuntime").then((module) => module.MusicBrowserRuntime),
    ),
  },
];

export function availableIntegrations(
  isAdmin: boolean,
  enabled: readonly string[] | undefined,
  desktop: boolean,
) {
  if (!isAdmin) return [];
  return integrations.filter(({ id, webOnly }) => !(desktop && webOnly) && enabled?.includes(id));
}

export function useAvailableIntegrations() {
  const { isAdmin, config } = useAuth();
  return availableIntegrations(isAdmin, config?.integrations, isDesktop);
}

export function IntegrationRuntime() {
  return useAvailableIntegrations().map(({ id, Runtime }) =>
    Runtime ? <Runtime key={id} /> : null,
  );
}
