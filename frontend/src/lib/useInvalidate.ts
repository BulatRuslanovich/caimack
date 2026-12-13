// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQueryClient } from "@tanstack/react-query";
import { useCallback } from "react";
import { invalidateScopes, type InvalidationScope } from "@/lib/queries";

export function useInvalidate() {
  const client = useQueryClient();

  return useCallback(
    (...scopes: InvalidationScope[]) => {
      void invalidateScopes(client, scopes);
    },
    [client],
  );
}
