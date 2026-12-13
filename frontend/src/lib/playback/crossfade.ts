// SPDX-License-Identifier: AGPL-3.0-only

export const CROSSFADE_CHOICES = [0, 3, 5, 8] as const;

const TICK_MS = 50;

export function fadeGains(progress: number): { outgoing: number; incoming: number } {
  const angle = (Math.min(Math.max(progress, 0), 1) * Math.PI) / 2;
  return { outgoing: Math.cos(angle), incoming: Math.sin(angle) };
}

type Channel = Pick<HTMLMediaElement, "volume" | "currentTime" | "ended" | "play" | "pause">;

interface Transition {
  outgoing: Channel;
  incoming: Channel;
  from: number;
  seconds: number;
  release: () => void;
}

export class Crossfade {
  private transition: Transition | null = null;
  private timer: ReturnType<typeof setInterval> | null = null;
  private volume = 1;
  private gains = new WeakMap<Channel, number>();

  get active(): boolean {
    return this.transition !== null;
  }

  get level(): number {
    return this.volume;
  }

  levelFor(channel: Channel): number {
    return this.volume * (this.gains.get(channel) ?? 1);
  }

  setGain(channel: Channel, gain: number): void {
    this.gains.set(channel, gain);
    this.tick();
  }

  start(outgoing: Channel, incoming: Channel, seconds: number, release: () => void): void {
    this.finish();

    this.transition = { outgoing, incoming, from: incoming.currentTime, seconds, release };
    this.tick();
    this.timer ??= setInterval(() => this.tick(), TICK_MS);
  }

  setLevel(volume: number): void {
    this.volume = volume;
    this.tick();
  }

  tick(): void {
    const transition = this.transition;
    if (!transition) return;

    const progress = (transition.incoming.currentTime - transition.from) / transition.seconds;
    if (progress >= 1 || transition.outgoing.ended) {
      this.finish();
      return;
    }

    const gains = fadeGains(progress);
    transition.outgoing.volume = this.levelFor(transition.outgoing) * gains.outgoing;
    transition.incoming.volume = this.levelFor(transition.incoming) * gains.incoming;
  }

  pause(): void {
    this.stopTimer();
    this.transition?.outgoing.pause();
  }

  resume(): void {
    const transition = this.transition;
    if (!transition) return;

    if (!transition.outgoing.ended) void transition.outgoing.play().catch(() => {});
    this.timer ??= setInterval(() => this.tick(), TICK_MS);
  }

  finish(): void {
    const transition = this.transition;
    if (!transition) return;

    this.transition = null;
    this.stopTimer();

    transition.incoming.volume = this.levelFor(transition.incoming);
    transition.outgoing.pause();
    transition.release();
  }

  private stopTimer(): void {
    if (this.timer === null) return;
    clearInterval(this.timer);
    this.timer = null;
  }
}
