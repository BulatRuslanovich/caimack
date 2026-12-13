// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useSyncExternalStore } from "react";
import { subscribeYandexMusic, yandexMusicToken } from "./yandexMusic";

function hasToken(): boolean {
  return yandexMusicToken() !== null;
}

export function useHasYandexToken() {
  return useSyncExternalStore(subscribeYandexMusic, hasToken, () => false);
}
