// SPDX-License-Identifier: AGPL-3.0-only
"use client";

import { onlineManager } from "@tanstack/react-query";
import { useSyncExternalStore } from "react";
import { isDesktop } from "@/desktop/runtime";

const subscribe = (listener: () => void) => onlineManager.subscribe(listener);

export function useBrowserOffline() {
  return useSyncExternalStore(
    subscribe,
    () => !isDesktop && (!onlineManager.isOnline() || !navigator.onLine),
    () => false,
  );
}
