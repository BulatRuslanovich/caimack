// SPDX-License-Identifier: AGPL-3.0-only

import dynamic from "next/dynamic";
import type { IntegrationModule } from "../types";

export const integration: IntegrationModule = {
  Settings: dynamic(() => import("./Settings").then((module) => module.YandexMusicSettings)),
};
