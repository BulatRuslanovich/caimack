// SPDX-License-Identifier: AGPL-3.0-only

import type { ConnectPlayback, ConnectSnapshot } from "./connect";

export const withinConnectLimit = (length: number) => length <= 10_000;

// Only the event stream can establish a connection. HTTP responses can outlive it.
export function snapshotConnection(
  previous: ConnectSnapshot,
  next: ConnectSnapshot,
  own: string | null,
  connection: string | null,
  transport: boolean,
) {
  const id = next.devices.find((device) => device.id === own)?.connectionId;
  if (!id || (!transport && !connection)) return null;
  if (
    connection &&
    (id !== connection || next.epoch !== previous.epoch || next.version < previous.version)
  )
    return null;
  return id;
}

export function sameQueue(
  active: ConnectPlayback | null,
  device: string | null,
  state: Pick<ConnectPlayback, "trackIds" | "order">,
) {
  return (
    active?.deviceId === device &&
    active.trackIds.length === state.trackIds.length &&
    active.trackIds.every((id, i) => id === state.trackIds[i] && active.order[i] === state.order[i])
  );
}

type Publish = (signal: AbortSignal) => Promise<void>;

// Commands are serialized by the transport. Each must await its own publication.
// Periodic ticks share one waiting slot and sample the player only when it runs.
export class ConnectReports {
  private tail = Promise.resolve();
  private pending?: { publish: Publish; result: Promise<void> };
  private background?: AbortController;

  request(publish: Publish, command?: AbortSignal): Promise<void> {
    if (command) {
      this.cancelBackground();
      return this.schedule(async () => {
        command.throwIfAborted();
        await publish(command);
        command.throwIfAborted();
      });
    }
    if (this.pending) {
      this.pending.publish = publish;
      return this.pending.result;
    }
    const result = this.schedule(async () => {
      if (this.pending?.result !== result) return;
      const job = this.pending;
      this.pending = undefined;
      const controller = new AbortController();
      this.background = controller;
      const timeout = setTimeout(() => controller.abort(), 8000);
      try {
        await job.publish(controller.signal);
      } finally {
        clearTimeout(timeout);
        this.background = undefined;
      }
    });
    this.pending = { publish, result };
    return result;
  }

  cancelBackground() {
    this.pending = undefined;
    this.background?.abort();
  }

  private schedule(run: () => Promise<void>) {
    const task = this.tail.then(run);
    this.tail = task.catch(() => {});
    return task;
  }
}
