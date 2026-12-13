// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { DEFAULTS, writeSettings } from "./settingsWrites";
import { queries } from "@/lib/queries";
import type { UserSettings } from "@/lib/types";
import { useAuth } from "@/contexts/AuthContext";

const DEFAULT_MAX_UPLOAD_BYTES = 200 * 1024 * 1024;
const DEFAULT_MAX_IMAGE_UPLOAD_BYTES = 8 * 1024 * 1024;

export function useSettings() {
  const signedIn = useAuth().user !== null;
  const client = useQueryClient();

  const config = useQuery({ ...queries.config(), enabled: signedIn });
  const saved = useQuery({ ...queries.settings(), enabled: signedIn });

  const { mutate: update } = useMutation({
    mutationFn: (changes: Partial<UserSettings>) => writeSettings(client, changes),
  });

  const settings = saved.data ?? DEFAULTS;
  return {
    ...settings,
    maxUploadBytes: config.data?.maxUploadBytes ?? DEFAULT_MAX_UPLOAD_BYTES,
    maxImageUploadBytes: config.data?.maxImageUploadBytes ?? DEFAULT_MAX_IMAGE_UPLOAD_BYTES,
    update,
  };
}
