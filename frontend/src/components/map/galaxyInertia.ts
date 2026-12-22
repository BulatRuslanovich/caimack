// SPDX-License-Identifier: AGPL-3.0-only

const DURATION = 210;
const MAX_IDLE = 70;

/** A short, bounded coast, measured in screen pixels and integrated over elapsed time. */
export class GalaxyInertia {
  private last = -Infinity;
  private start = 0;
  private progress = 1;
  private x = 0;
  private y = 0;
  private spin = false;

  get active() {
    return this.progress < 1;
  }

  stop() {
    this.progress = 1;
    this.last = -Infinity;
    this.x = this.y = 0;
  }

  sample(dx: number, dy: number, spin: boolean, now: number) {
    const dt = now - this.last;
    if (dt > MAX_IDLE || spin !== this.spin) this.stop();
    else {
      const rate = 0.6 / Math.max(dt, 8);
      this.x = 0.4 * this.x + dx * rate;
      this.y = 0.4 * this.y + dy * rate;
    }
    this.last = now;
    this.spin = spin;
  }

  release(now: number) {
    const speed = Math.hypot(this.x, this.y);
    if (speed < 0.08 || now - this.last > MAX_IDLE) {
      this.stop();
      return;
    }
    const scale = Math.min(55, (this.spin ? 26 : 44) / speed);
    this.x *= scale;
    this.y *= scale;
    this.start = now;
    this.progress = 0;
  }

  step(now: number) {
    const share = Math.max(0, Math.min(1, (now - this.start) / DURATION));
    const progress = 1 - (1 - share) ** 3;
    const delta = progress - this.progress;
    this.progress = progress;
    return { dx: this.x * delta, dy: this.y * delta, spin: this.spin };
  }
}
