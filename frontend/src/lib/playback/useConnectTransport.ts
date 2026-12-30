// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { api } from "@/lib/api";
import { deviceId } from "@/lib/events";
import { API_BASE, qs, refreshSession } from "@/lib/http";
import type { Track } from "@/lib/types";
import { useEffect, type Dispatch, type RefObject, type SetStateAction } from "react";
import { flushSync } from "react-dom";
import type { ConnectCommand, ConnectEnvelope, ConnectSnapshot } from "./connect";
import { applyConnectCommand } from "./connectCommands";
import { ConnectRetry } from "./connectRetry";
import { deviceName } from "./deviceName";
import type { PlayerActions, PlayerProgress, PlayerState } from "./playerTypes";
import type { RemoteView } from "./connectQueue";

export interface ConnectRenderer {
  local: PlayerState;
  localActions: PlayerActions;
  localProgress: PlayerProgress;
  output: (enabled: boolean) => void;
  load: (tracks: Track[], command: Extract<ConnectCommand, { type: "play" }>) => void;
  selectedId: string | null;
  remote: RemoteView | null;
  connected: boolean;
}
interface TransportInput {
  audiobookReceiverRef: RefObject<import("./useConnectPlayback").AudiobookReceiver | null>;
  userId: string | null;
  ownRef: RefObject<string | null>;
  connectionRef: RefObject<string | null>;
  currentSnapshotRef: RefObject<ConnectSnapshot>;
  latestRef: RefObject<ConnectRenderer>;
  wantsLocalRef: RefObject<boolean>;
  executionChainRef: RefObject<Promise<void>>;
  receive: (snapshot: ConnectSnapshot, transport: boolean) => void;
  receiveAudiobookExperiment: (enabled: boolean) => void;
  report: (signal?: AbortSignal, checkQueue?: boolean) => Promise<void>;
  setConnected: Dispatch<SetStateAction<boolean>>;
  setSelectedId: Dispatch<SetStateAction<string | null>>;
  setLease: Dispatch<SetStateAction<boolean>>;
}

export function useConnectTransport({
  userId,
  audiobookReceiverRef,
  ownRef,
  connectionRef,
  currentSnapshotRef,
  latestRef,
  wantsLocalRef,
  executionChainRef,
  receive,
  receiveAudiobookExperiment,
  report,
  setConnected,
  setSelectedId,
  setLease,
}: TransportInput) {
  useEffect(() => {
    if (!userId) return;
    ownRef.current = deviceId();
    let stopped = false;
    let source: EventSource | null = null;
    let retry: number | null = null;
    const backoff = new ConnectRetry();
    const executed = new Set<string>();
    const executing = new Set<AbortController>();
    const open = () => {
      if (stopped) return;
      const stream = (source = new EventSource(
        `${API_BASE}/playback/connect/events${qs({
          deviceId: ownRef.current ?? undefined,
          deviceName: deviceName(),
          audiobooks: true,
          audiobookExperiment: true,
        })}`,
      ));
      source.addEventListener("snapshot", (event) => {
        if (stopped || source !== stream) return;
        try {
          receive(JSON.parse(event.data) as ConnectSnapshot, true);
          if (!connectionRef.current) return;
          backoff.connected();
          setConnected(true);
        } catch {
          /* Ignore malformed events; reconnect supplies a complete snapshot. */
        }
      });
      source.addEventListener("audiobook-experiment", (event) => {
        if (stopped || source !== stream) return;
        if (event.data === "true") receiveAudiobookExperiment(true);
        else if (event.data === "false") receiveAudiobookExperiment(false);
      });
      source.addEventListener("command", (event) => {
        let envelope: ConnectEnvelope;
        try {
          envelope = JSON.parse(event.data) as ConnectEnvelope;
        } catch {
          return;
        }
        executionChainRef.current = executionChainRef.current
          .catch(() => {})
          .then(async () => {
            if (stopped || source !== stream || envelope.connectionId !== connectionRef.current)
              return;
            let error: string | null = null;
            const cancellation = new AbortController();
            executing.add(cancellation);
            const deadline = window.setTimeout(
              () => cancellation.abort(),
              Math.max(0, Date.parse(envelope.expiresAt) - Date.now()),
            );
            try {
              if (Date.parse(envelope.expiresAt) < Date.now())
                throw new Error("Playback command expired.");
              if (!executed.has(envelope.id)) {
                if (envelope.queueRevision !== null) await report(cancellation.signal, true);
                if (
                  envelope.queueRevision !== null &&
                  currentSnapshotRef.current.playback?.queueRevision !== envelope.queueRevision
                )
                  throw new Error("The playback queue changed.");
                if (envelope.command.type === "playAudiobook") {
                  const receiveBook = audiobookReceiverRef.current;
                  if (!receiveBook) throw new Error("Audiobooks unavailable.");
                  await receiveBook(envelope.command, cancellation.signal);
                } else {
                  await applyConnectCommand(
                    envelope.command,
                    latestRef.current.local,
                    latestRef.current.localActions,
                    (tracks, command) => {
                      cancellation.signal.throwIfAborted();
                      wantsLocalRef.current = true;
                      flushSync(() => {
                        setSelectedId(null);
                        setLease(true);
                        latestRef.current.output(true);
                        latestRef.current.load(tracks, command);
                      });
                    },
                    cancellation.signal,
                  );
                  if (envelope.command.type === "startRadio") {
                    wantsLocalRef.current = true;
                    flushSync(() => {
                      setSelectedId(null);
                      setLease(true);
                      latestRef.current.output(true);
                    });
                  }
                }
                executed.add(envelope.id);
                if (executed.size > 128) executed.delete(executed.values().next().value!);
                if (envelope.command.type !== "playAudiobook") {
                  // Let React commit the renderer state before publishing it and acknowledging.
                  await new Promise<void>((resolve) => setTimeout(resolve, 0));
                  for (let attempt = 0; ; attempt++) {
                    cancellation.signal.throwIfAborted();
                    try {
                      await report(cancellation.signal);
                      break;
                    } catch (reason) {
                      if (attempt >= 9) throw reason;
                      await new Promise((resolve) => setTimeout(resolve, 100));
                    }
                  }
                }
              }
            } catch (reason) {
              error = reason instanceof Error ? reason.message : "Playback command failed.";
            } finally {
              window.clearTimeout(deadline);
              executing.delete(cancellation);
            }
            if (!stopped && source === stream && envelope.connectionId === connectionRef.current)
              await api
                .connectAck(envelope.id, ownRef.current!, envelope.connectionId, error)
                .catch(() => {});
          });
      });
      stream.addEventListener("error", () => disconnect(stream));
    };
    const disconnect = (stream: EventSource) => {
      if (stopped || source !== stream) return;
      for (const command of executing) command.abort();
      setConnected(false);
      stream.close();
      source = null;
      connectionRef.current = null;
      retry = window.setTimeout(() => {
        retry = null;
        if (backoff.shouldRefresh(Date.now())) void refreshSession().finally(open);
        else open();
      }, backoff.delay());
    };
    const online = () => {
      if (retry === null) return;
      clearTimeout(retry);
      retry = null;
      open();
    };
    const heartbeat = window.setInterval(() => {
      const id = connectionRef.current;
      const stream = source;
      if (!id || !ownRef.current || !stream) return;
      void api.connectHeartbeat(ownRef.current, id).catch(() => {
        if (id === connectionRef.current) disconnect(stream);
      });
    }, 10_000);
    window.addEventListener("online", online);
    open();
    return () => {
      window.clearInterval(heartbeat);
      window.removeEventListener("online", online);
      stopped = true;
      for (const command of executing) command.abort();
      source?.close();
      if (retry !== null) clearTimeout(retry);
      connectionRef.current = null;
    };
  }, [
    userId,
    audiobookReceiverRef,
    ownRef,
    connectionRef,
    currentSnapshotRef,
    latestRef,
    wantsLocalRef,
    executionChainRef,
    receive,
    receiveAudiobookExperiment,
    report,
    setConnected,
    setSelectedId,
    setLease,
  ]);
}
