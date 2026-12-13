// SPDX-License-Identifier: AGPL-3.0-only

import { useEffect, useState } from "react";
import { useT } from "@/contexts/I18nContext";
import { useToast } from "@/lib/useToast";
import type { RadioSessionState } from "./playerTypes";
import {
  createSessionWriter,
  usePersistedPlayer,
  type PersistedPlayer,
  type SessionActivity,
} from "./usePlayerStorage";

export function usePlayerSession(
  userId: string | null,
  snapshot: PersistedPlayer,
  activity: SessionActivity,
  {
    restoreQueue,
    restorePreferences,
    restoreRadio,
    resumeAt,
  }: {
    restoreQueue: (saved: PersistedPlayer) => void;
    restorePreferences: (saved: PersistedPlayer) => void;
    restoreRadio: (saved: RadioSessionState) => void;
    resumeAt: (id: string | undefined, seconds: number) => void;
  },
) {
  const [restored, setRestored] = useState(false);
  const { notify } = useToast();
  const t = useT();
  const [writer] = useState(() =>
    userId ? createSessionWriter(userId, () => notify(t("player.storageFailed"), "error")) : null,
  );
  useEffect(() => {
    if (!writer || restored) return;
    let active = true;
    // User commands while IndexedDB is opening supersede the pending restore.
    const loading = activity.editRevision ? Promise.resolve(null) : writer.restore();
    void loading.then((saved) => {
      if (!active) return;
      if (saved) {
        restoreQueue(saved);
        restorePreferences(saved);
        if (saved.index >= 0) resumeAt(saved.queue[saved.index].id, saved.position);
        if (saved.radioSession) restoreRadio(saved.radioSession);
      }
      setRestored(true);
    });
    return () => {
      active = false;
    };
  }, [
    writer,
    restored,
    activity.editRevision,
    restoreQueue,
    restorePreferences,
    restoreRadio,
    resumeAt,
  ]);
  usePersistedPlayer(writer, snapshot, restored, activity);
}
