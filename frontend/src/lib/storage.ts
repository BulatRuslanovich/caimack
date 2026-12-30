// SPDX-License-Identifier: AGPL-3.0-only

type StorageArea = "local" | "session";

function areaOf(kind: StorageArea): Storage | null {
  try {
    return kind === "session" ? window.sessionStorage : window.localStorage;
  } catch {
    return null;
  }
}

export function readStored(key: string, kind: StorageArea = "local"): string | null {
  try {
    return areaOf(kind)?.getItem(key) ?? null;
  } catch {
    return null;
  }
}

export function writeStored(key: string, value: string | null, kind: StorageArea = "local"): void {
  try {
    const area = areaOf(kind);
    if (value === null) area?.removeItem(key);
    else area?.setItem(key, value);
  } catch {}
}

// A storage event only reaches other tabs. Notify local subscribers on writes as well.
export function storedSetting(key: string, onChange?: (value: string | null) => void) {
  const listeners = new Set<() => void>();
  const read = () => readStored(key);

  function notify(value: string | null) {
    onChange?.(value);
    for (const listener of listeners) listener();
  }

  function onStorage(event: StorageEvent) {
    if (event.key === key || event.key === null) notify(read());
  }

  return {
    read,
    write(value: string | null) {
      writeStored(key, value);
      notify(value);
    },
    subscribe(listener: () => void) {
      if (!listeners.size) window.addEventListener("storage", onStorage);
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
        if (!listeners.size) window.removeEventListener("storage", onStorage);
      };
    },
  };
}

export function readStoredJson(key: string, kind: StorageArea = "local"): unknown {
  const raw = readStored(key, kind);
  if (raw === null) return null;

  try {
    return JSON.parse(raw) as unknown;
  } catch {
    writeStored(key, null, kind);
    return null;
  }
}

export function writeStoredJson(key: string, value: unknown, kind: StorageArea = "local"): void {
  let serialized: string;
  try {
    serialized = JSON.stringify(value);
  } catch {
    return;
  }

  writeStored(key, serialized, kind);
}
