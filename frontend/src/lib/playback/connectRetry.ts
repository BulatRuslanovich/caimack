// SPDX-License-Identifier: AGPL-3.0-only

// EventSource hides HTTP status, so budget session renewal separately from retries.
export class ConnectRetry {
  private failures = 0;
  private refreshAfter = 0;

  connected() {
    this.failures = 0;
  }

  delay() {
    const ceiling = Math.min(30000, 2000 * 2 ** this.failures++);
    return Math.round(ceiling * (0.75 + Math.random() * 0.25));
  }

  shouldRefresh(now: number) {
    if (now < this.refreshAfter) return false;
    this.refreshAfter = now + 60000;
    return true;
  }
}
