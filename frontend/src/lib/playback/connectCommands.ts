// SPDX-License-Identifier: AGPL-3.0-only

import { repeatModes } from "./playerTypes";
import { api } from "@/lib/api";
import { withinConnectLimit } from "./connectReports";
import { tagSource } from "./playSource";
import type { ConnectCommand, LoadConnectQueue } from "./connect";
import type { PlayerActions, PlayerState } from "./playerTypes";
import type { Track } from "@/lib/types";

export async function lookupQueue(ids: string[], signal?: AbortSignal): Promise<Track[]> {
  const known = new Map<string, Track>();
  const unique = [...new Set(ids)];
  const limit = 500;
  for (let offset = 0; offset < unique.length; offset += limit) {
    signal?.throwIfAborted();
    for (const track of await api.lookupTracks(unique.slice(offset, offset + limit), signal))
      known.set(track.id, track);
  }
  return ids.map((id) => {
    const track = known.get(id);
    if (!track) throw new Error("A track is no longer available.");
    return track;
  });
}

export async function applyConnectCommand(
  command: ConnectCommand,
  state: PlayerState,
  actions: PlayerActions,
  load: LoadConnectQueue,
  signal?: AbortSignal,
): Promise<void> {
  signal?.throwIfAborted();
  const check = (index: number, id: string) => {
    if (state.queue[index]?.id !== id) throw new Error("The playback queue changed.");
  };
  switch (command.type) {
    case "setPlaying":
      if (state.isPlaying !== command.playing) actions.toggle();
      break;
    case "next":
      actions.next();
      break;
    case "previous":
      actions.previous();
      break;
    case "seek":
      actions.seek(command.positionSeconds);
      break;
    case "setVolume":
      actions.setVolume(command.volume);
      break;
    case "setMuted":
      if (state.muted !== command.muted) actions.toggleMute();
      break;
    case "setShuffle":
      actions.setShuffle(command.shuffle);
      break;
    case "setRepeat": {
      const steps =
        (repeatModes.indexOf(command.repeat) -
          repeatModes.indexOf(state.repeat) +
          repeatModes.length) %
        repeatModes.length;
      for (let i = 0; i < steps; i++) actions.cycleRepeat();
      break;
    }
    case "play": {
      const tracks = await lookupQueue(command.trackIds, signal);
      signal?.throwIfAborted();
      tagSource(command.trackIds, command.source ?? "queue");
      load(tracks, command);
      break;
    }
    case "enqueue": {
      if (!withinConnectLimit(state.queue.length + 1)) throw new Error("Remote queue is full.");
      const [track] = await lookupQueue([command.trackId], signal);
      signal?.throwIfAborted();
      if (command.next) actions.playNext(track);
      else actions.addToQueue(track);
      break;
    }
    case "remove":
      check(command.index, command.trackId);
      actions.removeFromQueue(command.index);
      break;
    case "jump":
      check(command.index, command.trackId);
      actions.jumpTo(command.index);
      break;
    case "skipQueueTo":
      check(command.index, command.trackId);
      actions.skipQueueTo(command.index);
      break;
    case "move":
      check(command.from, command.trackId);
      if (!state.queue[command.to]) throw new Error("The playback queue changed.");
      actions.moveInQueue(command.from, command.to);
      break;
    case "clear":
      actions.clearQueue();
      break;
    case "clearUpcoming": {
      const snapshot = actions.snapshotQueue();
      const current = snapshot.order.indexOf(snapshot.index);
      if (current < 0 || current === snapshot.order.length - 1) break;
      const queue = snapshot.order.slice(0, current + 1).map((index) => snapshot.queue[index]);
      actions.restoreQueue({ ...snapshot, queue, order: [...queue.keys()], index: current });
      break;
    }
    case "startRadio": {
      const seed = command.seedTrackId
        ? (await lookupQueue([command.seedTrackId], signal))[0]
        : null;
      signal?.throwIfAborted();
      if (!(await actions.startRadio(seed, signal))) throw new Error("Could not start the radio.");
      break;
    }
    case "setRadioFocus":
      actions.setRadioFocus(command.focus);
      break;
    case "setCrossfade":
      actions.setCrossfade(command.seconds);
      break;
    case "setSmartTransitions":
      actions.setSmartTransitions(command.enabled);
      break;
    case "setNormalizeVolume":
      actions.setNormalizeVolume(command.enabled);
      break;
    case "setAutoplay":
      actions.setAutoplay(command.enabled);
      break;
    case "setSleepTimer":
      actions.setSleepTimer(command.trackEnd ? "trackEnd" : command.minutes);
      break;
  }
}
