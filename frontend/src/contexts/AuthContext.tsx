// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { api } from "@/lib/api";
import { ApiError, onSessionExpired, refreshSession } from "@/lib/http";
import { describeDevice } from "@/lib/playback/deviceName";
import { queries } from "@/lib/queries";
import { cacheAppShell, clearStreamCache } from "@/lib/serviceWorker";
import { readSessionHint } from "@/lib/session/sessionHint";
import { renewalIntervalMs } from "@/lib/session/sessionRenewal";
import type { User } from "@/lib/types";
import { useRequiredContext } from "@/lib/useRequiredContext";
import { useTimeZoneSync } from "@/lib/useTimeZoneSync";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useRouter } from "next/navigation";
import { isDesktop } from "@/desktop/api";
import React, {
  createContext,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from "react";

interface AuthState {
  user: User | null;
  isAdmin: boolean;
  supportedIntegrations: readonly string[] | undefined;
  loading: boolean;
  signIn: (username: string, password: string) => Promise<void>;
  register: (token: string, username: string, password: string) => Promise<void>;
  signOut: () => Promise<void>;
}

const AuthContext = createContext<AuthState | null>(null);

let cachedHint: User | null = null;

function hintSnapshot(): User | null {
  cachedHint ??= readSessionHint();
  return cachedHint;
}

function subscribeToHint(): () => void {
  return () => {};
}

export function AuthProvider({
  children,
  initialUser = null,
}: {
  children: React.ReactNode;
  initialUser?: User | null;
}) {
  const cookieHint = useSyncExternalStore(subscribeToHint, hintSnapshot, () => initialUser);
  // Hydration parses the same hint twice. Preserve the server snapshot when all fields match.
  const hint =
    isDesktop ||
    (cookieHint?.id === initialUser?.id &&
      cookieHint?.username === initialUser?.username &&
      cookieHint?.isAdmin === initialUser?.isAdmin)
      ? initialUser
      : cookieHint;

  const [resolved, setResolved] = useState<{ user: User | null } | null>(null);
  const sessionCheck = useRef<AbortController | null>(null);
  const router = useRouter();
  const client = useQueryClient();

  const user = resolved ? resolved.user : hint;
  useTimeZoneSync(user?.id ?? null);
  const needsCheck = resolved === null;
  const loading = needsCheck && hint === null;

  const config = useQuery({ ...queries.config(), enabled: user !== null });
  const supportedIntegrations = config.data?.integrations;
  useSessionRenewal(user !== null, config.data?.accessTokenMinutes ?? 0);

  useEffect(() => {
    if (!needsCheck) return;
    const check = new AbortController();
    sessionCheck.current = check;

    // Do not consume the one-shot preload in a discarded StrictMode effect.
    queueMicrotask(() => {
      if (check.signal.aborted) return;
      api
        .me(check.signal)
        .then((me) => {
          if (!check.signal.aborted) setResolved({ user: me });
        })
        .catch((error: unknown) => {
          if (!check.signal.aborted) {
            const unavailable =
              error instanceof ApiError
                ? error.status >= 500 || error.status === 429
                : !navigator.onLine || error instanceof TypeError;
            setResolved({ user: unavailable ? hint : null });
          }
        });
    });
    return () => check.abort();
  }, [hint, needsCheck]);

  const endSession = useCallback(() => {
    sessionCheck.current?.abort();
    cachedHint = null;
    client.clear();
    setResolved({ user: null });
    router.replace("/login");
  }, [client, router]);

  useEffect(() => {
    const signedOut = () => {
      void clearStreamCache().catch(() => {});
      endSession();
    };
    const unsubscribe = onSessionExpired(signedOut);
    if (isDesktop) window.addEventListener("caimack:signed-out", signedOut);
    return () => {
      unsubscribe();
      if (isDesktop) window.removeEventListener("caimack:signed-out", signedOut);
    };
  }, [endSession]);

  useEffect(() => {
    if (user) void cacheAppShell();
  }, [user]);

  const signIn = useCallback(async (username: string, password: string) => {
    const user = await api.login(username, password, describeDevice(navigator.userAgent));
    sessionCheck.current?.abort();
    setResolved({ user });
  }, []);

  const register = useCallback(async (token: string, username: string, password: string) => {
    const deviceName = describeDevice(navigator.userAgent);
    const user = await api.register({ token, username, password, deviceName });
    sessionCheck.current?.abort();
    setResolved({ user });
  }, []);

  const signOut = useCallback(async () => {
    try {
      await api.logout();
    } finally {
      await clearStreamCache().catch(() => {});
      endSession();
    }
  }, [endSession]);

  const value = useMemo<AuthState>(
    () => ({
      user,
      isAdmin: user?.isAdmin ?? false,
      supportedIntegrations,
      loading,
      signIn,
      register,
      signOut,
    }),
    [user, supportedIntegrations, loading, signIn, register, signOut],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  return useRequiredContext(AuthContext, "useAuth", "AuthProvider");
}

function useSessionRenewal(signedIn: boolean, accessTokenMinutes: number): void {
  useEffect(() => {
    if (!signedIn || accessTokenMinutes <= 0) return;

    const intervalMs = renewalIntervalMs(accessTokenMinutes);
    let lastRenewedAt = Date.now();

    const renew = () => {
      lastRenewedAt = Date.now();
      void refreshSession();
    };

    const timer = window.setInterval(renew, intervalMs);

    const onVisible = () => {
      if (document.visibilityState !== "visible") return;
      if (Date.now() - lastRenewedAt >= intervalMs) renew();
    };

    document.addEventListener("visibilitychange", onVisible);

    return () => {
      window.clearInterval(timer);
      document.removeEventListener("visibilitychange", onVisible);
    };
  }, [signedIn, accessTokenMinutes]);
}
