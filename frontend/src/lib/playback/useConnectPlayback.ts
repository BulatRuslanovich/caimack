// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useT } from "@/contexts/I18nContext";
import { api } from "@/lib/api";
import { randomUuid } from "@/lib/randomUuid";
import type { Track } from "@/lib/types";
import { useRequiredContext } from "@/lib/useRequiredContext";
import { useToast } from "@/lib/useToast";
import { replaceEqualDeep } from "@tanstack/react-query";
import {
  createContext,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type RefObject,
} from "react";
import { flushSync } from "react-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { queries } from "@/lib/queries";
import { ConnectReports, withinConnectLimit, sameQueue } from "./connectReports";
import { CommandQueue } from "./commandQueue";
import type {
  ActiveBook,
  AudiobookHandoff,
  ConnectCommand,
  ConnectDevice,
  ConnectPlayback,
  ConnectSnapshot,
} from "./connect";
import { positionAt, remoteState } from "./connect";
import { applyConnectCommand, lookupQueue } from "./connectCommands";
import type { PlayerActions, PlayerProgress, PlayerState } from "./playerTypes";
import { queueEntries } from "./queueEntries";
import { packRadioEntries, unpackRadioEntries } from "./radioEntries";
import { useConnectTransport, type ConnectRenderer } from "./useConnectTransport";
import { useRemotePlaybackView, type RemoteView } from "./useRemotePlaybackView";

export type AudiobookReceiver = (command: AudiobookHandoff, signal: AbortSignal) => Promise<void>;

const DEVICE_FALLBACK_DELAY_MS = 30_000;

interface ConnectControls {
  activeBook: ActiveBook | null;
  audiobookReceiverRef: RefObject<AudiobookReceiver | null>;
  devices: ConnectDevice[];
  selectedId: string | null;
  selectedName: string;
  connected: boolean;
  available: boolean;
  pending: boolean;
  select: (device: string | null) => Promise<void>;
}

export const ConnectContext = createContext<ConnectControls | null>(null);
export const useConnect = () => useRequiredContext(ConnectContext, "useConnect", "PlayerProvider");

function playbackState(
  state: PlayerState,
  progress: PlayerProgress,
): Omit<ConnectPlayback, "deviceId" | "queueRevision" | "reportedAt"> {
  return {
    trackIds: state.queue.map((track) => track.id),
    index: Math.max(0, state.currentIndex),
    order: state.queueOrder,
    positionSeconds: progress.getPosition(),
    isPlaying: state.isPlaying,
    buffering: state.buffering,
    volume: state.volume,
    muted: state.muted,
    shuffle: state.shuffle,
    repeat: state.repeat,
    radio: packRadioEntries(state.queue, state.radioSession),
    collection: state.collection,
    crossfade: state.crossfade,
    smartTransitions: state.smartTransitions,
    normalizeVolume: state.normalizeVolume,
    autoplay: state.autoplay,
    sleepTimer: state.sleepTimer,
  };
}

export function useConnectPlayback(
  userId: string | null,
  local: PlayerState,
  localActions: PlayerActions,
  localProgress: PlayerProgress,
  output: (enabled: boolean) => void,
  load: (tracks: Track[], command: Extract<ConnectCommand, { type: "play" }>) => void,
  receiveAudiobookExperiment: (enabled: boolean) => void,
) {
  const t = useT();
  const client = useQueryClient();
  const { notifyError } = useToast();
  const [snapshot, setSnapshot] = useState<ConnectSnapshot>({
    epoch: "",
    version: 0,
    devices: [],
    playback: null,
  });
  const [connected, setConnected] = useState(false);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const trackTransfers = selectedId !== null || (connected && snapshot.devices.length > 1);
  const transferSettings = useQuery({
    ...queries.settings(),
    enabled: userId !== null && trackTransfers,
    refetchInterval: trackTransfers ? 5000 : false,
    staleTime: 0,
  });
  const disableAutoTransfer = transferSettings.data?.disableAutoTransfer ?? true;
  const disableAutoTransferRef = useRef(disableAutoTransfer);
  useLayoutEffect(() => {
    disableAutoTransferRef.current = disableAutoTransfer;
  }, [disableAutoTransfer]);
  const [selectedName, setSelectedName] = useState("");
  const [remote, setRemote] = useState<RemoteView | null>(null);
  const [pending, setPending] = useState(0);
  const [lease, setLease] = useState(false);
  const own = useRef<string | null>(null);
  const audiobookReceiverRef = useRef<AudiobookReceiver | null>(null);
  const connection = useRef<string | null>(null);
  const currentSnapshot = useRef(snapshot);
  const latest = useRef<ConnectRenderer>({
    local,
    localActions,
    localProgress,
    output,
    load,
    selectedId,
    remote,
    connected,
  });
  const wantsLocal = useRef(false);
  const [commandQueue] = useState(() => new CommandQueue<ConnectCommand>());
  const executionChain = useRef(Promise.resolve());
  const [reports] = useState(() => new ConnectReports());
  const overLimit = !withinConnectLimit(local.queue.length);
  useEffect(() => {
    if (connected && snapshot.devices.length > 1 && !selectedId && overLimit)
      notifyError(new Error(t("connect.queueLimit")));
  }, [connected, snapshot.devices.length, selectedId, overLimit, notifyError, t]);
  useEffect(() => {
    if (!connected || selectedId || overLimit) reports.cancelBackground();
    return () => reports.cancelBackground();
  }, [connected, selectedId, overLimit, reports, userId]);
  const lastReport = useRef<{ connectionId: string; state: ReturnType<typeof playbackState> }>(
    null,
  );
  const selectionEpoch = useRef(0);
  const playlistRadioRequest = useRef(0);
  const beginPlaylistRadio = useCallback(() => {
    const epoch = selectionEpoch.current;
    const request = ++playlistRadioRequest.current;
    return () => epoch === selectionEpoch.current && request === playlistRadioRequest.current;
  }, []);
  const fallenBackFrom = useRef<number | null>(null);
  const hydrated = useRef(0);
  useLayoutEffect(() => {
    latest.current = {
      local,
      localActions,
      localProgress,
      output,
      load,
      selectedId,
      remote,
      connected,
    };
  }, [local, localActions, localProgress, output, load, selectedId, remote, connected]);

  const receive = useCallback((next: ConnectSnapshot) => {
    if (
      next.epoch === currentSnapshot.current.epoch &&
      next.version < currentSnapshot.current.version
    )
      return;
    const oldBook = currentSnapshot.current.audiobook;
    currentSnapshot.current = next;
    if (
      next.audiobook &&
      next.audiobook.deviceId !== own.current &&
      next.audiobook.deviceId !== oldBook?.deviceId &&
      latest.current.local.isPlaying
    ) {
      latest.current.localActions.pause();
    }
    setSnapshot(next);
    connection.current =
      next.devices.find((device) => device.id === own.current)?.connectionId ?? null;
    const active = next.playback;
    const named = next.devices.find(
      (device) => device.id === (latest.current.selectedId ?? active?.deviceId),
    );
    if (named) setSelectedName(named.name);
    if (
      next.audiobook ||
      !active ||
      active.deviceId === own.current ||
      !next.devices.some((device) => device.id === active.deviceId)
    )
      return;
    if (!latest.current.selectedId && !latest.current.local.isPlaying && !wantsLocal.current) {
      latest.current.localActions.pause();
      latest.current.output(false);
      setSelectedId(active.deviceId);
    }
    const revision = ++hydrated.current;
    const known = new Map(
      [...latest.current.local.queue, ...(latest.current.remote?.tracks ?? [])].map((track) => [
        track.id,
        track,
      ]),
    );
    const missing = [...new Set(active.trackIds)].filter((id) => !known.has(id));
    const finish = (tracks: Track[]) => {
      if (revision !== hydrated.current) return;
      for (const track of tracks) known.set(track.id, track);
      if (active.trackIds.some((id) => !known.has(id))) return;
      setRemote((previous) => {
        const shared = replaceEqualDeep(previous, {
          active,
          tracks: unpackRadioEntries(
            active.trackIds.map((id) => known.get(id)!),
            active.radio,
          ),
          receivedAt:
            previous?.active.reportedAt === active.reportedAt
              ? previous.receivedAt
              : performance.now(),
        });
        return { ...shared, tracks: queueEntries(shared.tracks, previous?.tracks) };
      });
    };
    if (!missing.length) finish([]);
    else
      void lookupQueue(missing)
        .then(finish)
        .catch(() => {});
  }, []);

  const report = useCallback(
    (signal?: AbortSignal, checkQueue = false) => {
      const requestedConnection = connection.current;
      return reports.request(async (requestSignal) => {
        const value = latest.current;
        const id = connection.current;
        if (
          !id ||
          id !== requestedConnection ||
          currentSnapshot.current.devices.length < 2 ||
          value.selectedId ||
          (!value.local.queue.length && currentSnapshot.current.playback?.deviceId !== own.current)
        )
          return;
        if (!withinConnectLimit(value.local.queue.length)) {
          if (signal) throw new Error(t("connect.queueLimit"));
          return;
        }
        const state = playbackState(value.local, value.localProgress);
        if (checkQueue && sameQueue(currentSnapshot.current.playback, own.current, state)) return;
        const previous = lastReport.current;
        if (
          !signal &&
          !state.isPlaying &&
          currentSnapshot.current.playback?.deviceId === own.current &&
          previous?.connectionId === id &&
          replaceEqualDeep(previous.state, state) === previous.state
        ) {
          return;
        }
        const next = await api.connectReport(own.current!, id, state, requestSignal);
        requestSignal.throwIfAborted();
        if (signal && (id !== connection.current || !sameQueue(next.playback, own.current, state)))
          throw new Error(t("connect.changed"));
        lastReport.current = { connectionId: id, state };
        if (id === connection.current && !latest.current.selectedId) receive(next);
      }, signal);
    },
    [receive, reports, t],
  );

  useConnectTransport({
    userId,
    audiobookReceiverRef,
    ownRef: own,
    connectionRef: connection,
    currentSnapshotRef: currentSnapshot,
    latestRef: latest,
    wantsLocalRef: wantsLocal,
    executionChainRef: executionChain,
    receive,
    receiveAudiobookExperiment,
    report,
    setConnected,
    setSelectedId,
    setLease,
  });

  const hasPeer = snapshot.devices.length > 1;
  useEffect(() => {
    if (!connected || !hasPeer || selectedId) return;
    void report().catch(() => {});
    const interval = window.setInterval(() => void report().catch(() => {}), 2000);
    return () => clearInterval(interval);
  }, [connected, hasPeer, selectedId, local, report]);

  const available =
    connected &&
    (selectedId === null || snapshot.devices.some((device) => device.id === selectedId));
  const takeLocal = useCallback((automatic: boolean) => {
    if (automatic && disableAutoTransferRef.current) return;
    const value = latest.current;
    const target = value.selectedId;
    if (!target) return;
    fallenBackFrom.current = automatic ? selectionEpoch.current : null;
    selectionEpoch.current += 1;
    wantsLocal.current = true;
    const view = value.remote?.active.deviceId === target ? value.remote : null;
    flushSync(() => {
      setSelectedId(null);
      setLease(true);
      value.output(true);
      if (!view?.tracks.length) return;
      const { active, tracks, receivedAt } = view;
      const position = positionAt(
        active,
        receivedAt,
        performance.now(),
        tracks[active.index]?.durationSeconds ?? 0,
        value.connected && currentSnapshot.current.devices.some((device) => device.id === target),
      );
      value.load(tracks, {
        type: "play",
        trackIds: active.trackIds,
        index: active.index,
        positionSeconds: position,
        playing: active.isPlaying && !currentSnapshot.current.audiobook,
        shuffle: active.shuffle,
        repeat: active.repeat,
        order: active.order,
        radio: active.radio,
        collection: active.collection,
      });
    });
  }, []);

  useEffect(() => {
    if (!userId || !selectedId || available || disableAutoTransfer) return;
    const epoch = selectionEpoch.current;
    let cancelled = false;
    let timer: number;
    const confirmTransfer = async () => {
      const settings = await client
        .fetchQuery({ ...queries.settings(), staleTime: 0 })
        .catch(() => null);
      if (cancelled) return;
      if (!settings) {
        timer = window.setTimeout(confirmTransfer, 5000);
        return;
      }
      if (settings.disableAutoTransfer !== false) return;
      if (epoch !== selectionEpoch.current || latest.current.selectedId !== selectedId) return;
      if (
        !latest.current.connected ||
        !currentSnapshot.current.devices.some((device) => device.id === selectedId)
      )
        takeLocal(true);
    };
    timer = window.setTimeout(confirmTransfer, DEVICE_FALLBACK_DELAY_MS);
    return () => {
      cancelled = true;
      window.clearTimeout(timer);
    };
  }, [client, userId, selectedId, available, disableAutoTransfer, takeLocal]);

  const send = useCallback(
    (
      command: ConnectCommand,
      queueRevision?: number,
      reportError = true,
      replayLocal = true,
    ): Promise<void> => {
      const target = latest.current.selectedId;
      const epoch = selectionEpoch.current;
      if (!target) return Promise.reject(new Error("No playback device selected."));
      setPending((value) => value + 1);
      const coalesce =
        command.type === "seek" || command.type === "setVolume"
          ? `${epoch}:${target}:${command.type}`
          : undefined;
      const task = commandQueue
        .enqueue(
          command,
          async (command) => {
            const isFallback = () =>
              fallenBackFrom.current === epoch &&
              selectionEpoch.current === epoch + 1 &&
              latest.current.selectedId === null;
            const replay = async () => {
              if (!replayLocal || queueRevision !== undefined) return;
              const value = latest.current;
              await applyConnectCommand(command, value.local, value.localActions, value.load);
            };
            if (isFallback()) {
              if (reportError) await replay();
              return;
            }
            if (epoch !== selectionEpoch.current || latest.current.selectedId !== target)
              throw new Error(t("connect.changed"));
            if (
              !latest.current.connected ||
              !currentSnapshot.current.devices.some((device) => device.id === target)
            ) {
              if (reportError) throw new Error(t("connect.offline"));
              return;
            }
            if (
              (command.type === "play" && !withinConnectLimit(command.trackIds.length)) ||
              (command.type === "enqueue" &&
                !withinConnectLimit((currentSnapshot.current.playback?.trackIds.length ?? 0) + 1))
            )
              throw new Error(t("connect.queueLimit"));
            try {
              const next = await api.connectCommand(randomUuid(), target, command, queueRevision);
              if (epoch === selectionEpoch.current) receive(next);
            } catch (reason) {
              if (!isFallback()) throw reason;
              if (reportError) await replay();
            }
          },
          coalesce,
        )
        .catch((reason) => {
          if (reportError) notifyError(reason);
          throw reason;
        })
        .finally(() => setPending((value) => value - 1));
      return task;
    },
    [commandQueue, notifyError, receive, t],
  );

  const pauseForAudiobook = useCallback(() => {
    const { selectedId, connected, localActions } = latest.current;
    localActions.pause();
    if (
      selectedId &&
      connected &&
      currentSnapshot.current.devices.some(({ id }) => id === selectedId)
    ) {
      // This handoff is best-effort. A disconnected music device must not interrupt local playback.
      void send({ type: "setPlaying", playing: false }, undefined, false).catch(() => {});
    }
  }, [send]);

  const select = useCallback(
    async (device: string | null) => {
      const target = device === own.current ? null : device;
      if (target === latest.current.selectedId) return;
      if (!target) {
        takeLocal(false);
        return;
      }
      if (
        !latest.current.connected ||
        !currentSnapshot.current.devices.some((device) => device.id === target)
      ) {
        const error = new Error(t("connect.offline"));
        notifyError(error);
        throw error;
      }
      void client.fetchQuery({ ...queries.settings(), staleTime: 0 }).catch(() => {});
      const value = latest.current;
      const visible =
        value.selectedId && value.remote
          ? {
              state: remoteState(value.remote.active, value.remote.tracks),
              position: positionAt(
                value.remote.active,
                value.remote.receivedAt,
                performance.now(),
                value.remote.tracks[value.remote.active.index]?.durationSeconds ?? 0,
                value.connected,
              ),
            }
          : { state: value.local, position: value.localProgress.getPosition() };
      const active = currentSnapshot.current.playback;
      if (active?.deviceId !== target && !withinConnectLimit(visible.state.queue.length)) {
        const error = new Error(t("connect.queueLimit"));
        notifyError(error);
        throw error;
      }
      selectionEpoch.current += 1;
      const transfer: ConnectCommand = {
        type: "play",
        trackIds: visible.state.queue.map((track) => track.id),
        index: Math.max(0, visible.state.currentIndex),
        positionSeconds: visible.position,
        playing: visible.state.isPlaying,
        shuffle: visible.state.shuffle,
        repeat: visible.state.repeat,
        order: visible.state.queueOrder,
        radio: packRadioEntries(visible.state.queue, visible.state.radioSession),
        collection: visible.state.collection,
      };
      wantsLocal.current = false;
      flushSync(() => {
        value.localActions.pause();
        value.output(false);
        setLease(false);
        setSelectedId(target);
      });
      if (active?.deviceId === target) receive(currentSnapshot.current);
      else if (transfer.trackIds.length) {
        setRemote({
          active: {
            ...playbackState(visible.state, {
              ...value.localProgress,
              getPosition: () => visible.position,
            }),
            deviceId: target,
            queueRevision: 0,
            reportedAt: new Date().toISOString(),
          },
          tracks: visible.state.queue,
          receivedAt: performance.now(),
        });
        await send(transfer, undefined, true, false);
      }
    },
    [client, notifyError, receive, send, t, takeLocal],
  );

  const continueHere = useCallback(async () => {
    try {
      await select(null);
      return true;
    } catch (reason) {
      notifyError(reason);
      return false;
    }
  }, [select, notifyError]);

  const patchRemote = useCallback(
    (id: string, changes: Partial<Track>) => {
      localActions.patchTrack(id, changes);
      setRemote((previous) =>
        previous
          ? {
              ...previous,
              tracks: previous.tracks.map((track) =>
                track.id === id ? { ...track, ...changes } : track,
              ),
            }
          : previous,
      );
    },
    [localActions],
  );
  const view = useRemotePlaybackView({
    selectedId,
    remote,
    available,
    local,
    localActions,
    beginPlaylistRadio,
    localProgress,
    send,
    continueHere,
    patchTrack: patchRemote,
  });
  const controls = useMemo<ConnectControls>(
    () => ({
      audiobookReceiverRef,
      activeBook: snapshot.audiobook ?? null,
      devices: snapshot.devices,
      selectedId,
      selectedName: selectedId
        ? snapshot.devices.find((device) => device.id === selectedId)?.name ||
          selectedName ||
          t("player.anotherDevice")
        : t("connect.thisDevice"),
      connected,
      available,
      pending: pending > 0,
      select,
    }),
    [
      snapshot.devices,
      snapshot.audiobook,
      selectedId,
      selectedName,
      t,
      connected,
      available,
      pending,
      select,
    ],
  );
  return {
    ...view,
    controls,
    pauseForAudiobook,
    shouldHold: !selectedId && (local.isPlaying || lease),
    report,
    claimed: () => setLease(true),
    displaced: () => {
      setLease(false);
      wantsLocal.current = false;
    },
  };
}
