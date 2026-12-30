// SPDX-License-Identifier: AGPL-3.0-only

import { MathUtils } from "three";
import { GalaxyCamera, flightView, type CameraView, type Flight } from "./galaxyCamera";
import { GalaxyCatalog, type GalaxyStar } from "./galaxyCatalog";
import { MAX_DISTANCE, MIN_DISTANCE } from "./galaxyMath";

const HISTORY_LIMIT = 20;
const ROTATION_SPEED = 0.055;

export type FollowState = "off" | "active" | "waiting";
type Framing = "home" | "track" | "free";
interface Bookmark {
  view: CameraView;
  framing: Framing;
  anchorId: string | null;
  zoom: number;
}

export class GalaxyNavigation {
  readonly camera = new GalaxyCamera();
  catalog = new GalaxyCatalog([]);
  anchorId: string | null = null;
  follow: FollowState = "off";
  flight: Flight | null = null;
  private readonly history: Bookmark[] = [];
  private width = 0;
  private height = 0;
  private framing: Framing = "home";
  private motion = false;
  private currentId: string | null = null;
  private playing = false;
  private lastFrame = 0;
  private wheelAt = -Infinity;

  constructor(private readonly now = () => performance.now()) {}

  get canGoBack() {
    return this.history.length > 0;
  }

  get atHome() {
    return this.framing === "home" && !this.flight;
  }

  get cruising() {
    return this.motion && this.follow === "active" && this.playing;
  }

  get anchor() {
    return this.anchorId ? this.catalog.byId.get(this.anchorId) : undefined;
  }

  // Keep the meaning of a saved view across orientation and player layout changes.
  private reframe(view: CameraView) {
    if (this.framing === "home") return this.camera.overview();
    const star = this.anchor;
    if (this.framing === "track" && star) {
      const radius = this.catalog.focusRadius(star);
      view.target.copy(star.position);
      view.offset.radius = this.camera.focus(star.position, radius).offset.radius;
    }
    return view;
  }

  resize(width: number, height: number) {
    const changed = width !== this.width || height !== this.height;
    this.width = width;
    this.height = height;
    if (!width || !height || !this.catalog.stars.length) return;
    this.camera.resize(width, height, this.catalog.centre, this.catalog.positions);
    if (this.framing === "home" || (changed && this.framing === "track")) {
      if (this.flight) this.flight.to = this.reframe(this.flight.to);
      else this.camera.apply(this.reframe(this.camera.snapshot()));
    }
  }

  setCatalog(catalog: GalaxyCatalog) {
    const old = this.anchor;
    this.catalog = catalog;
    if (!this.anchor) this.anchorId = null;
    this.resize(this.width, this.height);
    if (
      this.follow === "waiting" ||
      (this.follow === "active" && (!this.anchor || !old?.position.equals(this.anchor.position)))
    ) {
      this.followCurrent();
    }
  }

  setMotion(enabled: boolean) {
    this.motion = enabled;
    if (!enabled && this.flight) {
      this.camera.apply(this.flight.to);
      this.flight = null;
    }
  }

  setPlayback(id: string | null, playing: boolean) {
    const changed = id !== this.currentId;
    this.currentId = id;
    this.playing = playing;
    if (changed && this.follow !== "off") this.followCurrent();
  }

  private fly(to: CameraView, duration = 660, curved = false) {
    if (this.motion) {
      this.flight = { from: this.camera.snapshot(), to, start: this.now(), duration, curved };
    } else {
      this.flight = null;
      this.camera.apply(to);
    }
  }

  private remember() {
    this.history.push({
      view: this.camera.snapshot(),
      anchorId: this.anchorId,
      framing: this.framing,
      zoom: this.camera.zoom,
    });
    if (this.history.length > HISTORY_LIMIT) this.history.shift();
  }

  /** Interrupt at the last rendered frame, without jumping to the end of the flight. */
  interrupt() {
    this.follow = "off";
    if (this.flight) this.framing = "free";
    this.flight = null;
  }

  beginGesture(wheel = false) {
    this.interrupt();
    const now = this.now();
    if (!wheel || now - this.wheelAt > 350) this.remember();
    this.wheelAt = wheel ? now : -Infinity;
    this.framing = "free";
  }

  back() {
    const previous = this.history.pop();
    if (!previous) return;
    this.interrupt();
    this.wheelAt = -Infinity;
    this.anchorId =
      previous.anchorId && this.catalog.byId.has(previous.anchorId) ? previous.anchorId : null;
    this.framing = previous.framing;
    if (this.framing === "free")
      previous.view.offset.radius = this.camera.overview().offset.radius / previous.zoom;
    this.fly(this.reframe(previous.view));
  }

  reset() {
    const home = this.atHome;
    if (!home) this.beginGesture();
    this.anchorId = null;
    this.follow = "off";
    this.framing = "home";
    if (!home) this.fly(this.camera.overview());
  }

  zoomBy(factor: number) {
    const to =
      this.follow === "active"
        ? this.camera.snapshot()
        : (this.flight?.to ?? this.camera.snapshot());
    this.beginGesture();
    to.offset.radius = MathUtils.clamp(
      to.offset.radius / factor,
      MIN_DISTANCE,
      Math.max(MAX_DISTANCE, this.camera.overview().offset.radius),
    );
    this.fly(to, 250);
  }

  private approach(star: GalaxyStar, automatic: boolean) {
    const radius = this.catalog.focusRadius(star);
    const to = this.camera.focus(star.position, radius);
    const distance = this.camera.target.distanceTo(star.position);
    // Resuming on the same song should preserve the current view and history.
    const settled = distance < 1e-8 && Math.abs(to.offset.radius - this.camera.distance) < 1e-8;
    if (settled) this.flight = null;
    else {
      if (!automatic || this.follow !== "active") this.remember();
      this.fly(to, automatic ? Math.min(2450, 1150 + distance * 1700) : 720, automatic);
    }
    this.wheelAt = -Infinity;
    this.anchorId = star.point.id;
    this.framing = "track";
  }

  locate(id: string) {
    const star = this.catalog.byId.get(id);
    if (!star) return;
    this.interrupt();
    this.approach(star, false);
  }

  private followCurrent() {
    const star = this.currentId && this.catalog.byId.get(this.currentId);
    if (!star) {
      this.flight = null;
      this.anchorId = null;
      if (this.framing !== "home") this.framing = "free";
      this.follow = "waiting";
      return;
    }
    this.approach(star, true);
    this.follow = "active";
  }

  toggleFollow() {
    const start = this.follow === "off";
    this.interrupt();
    if (start) this.followCurrent();
  }

  step(now: number) {
    const delta = MathUtils.clamp(now - this.lastFrame, 0, 50) / 1000;
    this.lastFrame = now;
    if (this.flight) {
      const { from, to, start, duration, curved } = this.flight;
      const t = MathUtils.clamp((now - start) / duration, 0, 1);
      this.camera.apply(t === 1 ? to : flightView(from, to, t, curved));
      if (t === 1) this.flight = null;
    } else if (this.cruising) {
      this.camera.rotate(ROTATION_SPEED * delta, 0);
    }
  }
}
