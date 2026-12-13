// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import dynamic from "next/dynamic";
import type { ComponentType, ReactNode } from "react";
import { useAuth } from "@/contexts/AuthContext";
import { isDesktop } from "@/desktop/runtime";
import { MusicBrowserRuntime } from "./vk/MusicBrowserRuntime";

interface Integration {
  id: string;
  webOnly?: boolean;
  Settings: ComponentType;
  Runtime?: ComponentType<{ children: ReactNode; available: boolean }>;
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
    Runtime: MusicBrowserRuntime,
  },
];

export function useAvailableIntegrations() {
  const { isAdmin, supportedIntegrations } = useAuth();
  if (!isAdmin) return [];
  return integrations.filter(
    ({ id, webOnly }) => !(isDesktop && webOnly) && supportedIntegrations?.includes(id),
  );
}

export function IntegrationRuntime({ children }: { children: ReactNode }) {
  const available = useAvailableIntegrations();
  return integrations.reduceRight(
    (content, { id, Runtime }) =>
      Runtime ? (
        <Runtime key={id} available={available.some((entry) => entry.id === id)}>
          {content}
        </Runtime>
      ) : (
        content
      ),
    children,
  );
}
