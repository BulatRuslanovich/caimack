// SPDX-License-Identifier: AGPL-3.0-only

import { MathUtils } from "three";
import { GalaxyCamera, flightView, type CameraView, type Flight } from "./galaxyCamera";
import { GalaxyCatalog, type GalaxyStar } from "./galaxyCatalog";
import { MAX_DISTANCE, MIN_DISTANCE } from "./galaxyMath";

const HISTORY_LIMIT = 20;
const TOUR_DWELL_MS = 5500;
const ROTATION_SPEED = 0.055;

export type Pilot = "off" | "active" | "waiting" | "paused";
export type PilotMode = "follow" | "explore";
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
  pilot: Pilot = "off";
  mode: PilotMode = "explore";
  flight: Flight | null = null;
  private readonly history: Bookmark[] = [];
  private width = 0;
  private height = 0;
  private framing: Framing = "home";
  private motion = false;
  private currentId: string | null = null;
  private playing = false;
  private nextStop = 0;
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
    return this.motion && this.pilot === "active" && (this.mode === "explore" || this.playing);
  }

  get anchor() {
    return this.anchorId ? this.catalog.byId.get(this.anchorId) : undefined;
  }

  // Keep the meaning of a saved view across orientation and player layout changes.
  private reframe(view: CameraView) {
    if (this.framing === "home") return this.camera.overview();
    const star = this.anchor;
    if (this.framing === "track" && star) {
      const { radius } = this.catalog.neighbourhood(star);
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
      this.pilot === "waiting" ||
      (this.pilot === "active" && (!this.anchor || !old?.position.equals(this.anchor.position)))
    ) {
      this.automaticTarget();
    }
  }

  setMotion(enabled: boolean) {
    this.motion = enabled;
    if (!enabled && this.flight) {
      this.camera.apply(this.flight.to);
      this.flight = null;
    }
    if (!enabled && this.mode === "explore" && this.pilot === "active") this.pilot = "paused";
  }

  setPlayback(id: string | null, playing: boolean) {
    const changed = id !== this.currentId;
    this.currentId = id;
    this.playing = playing;
    if (this.pilot === "off") this.mode = id ? "follow" : "explore";
    if (
      changed &&
      this.mode === "follow" &&
      (this.pilot === "active" || this.pilot === "waiting")
    ) {
      this.automaticTarget();
    }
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
    if (this.pilot === "active" || this.pilot === "waiting") this.pilot = "paused";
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
    this.pilot = "off";
    this.mode = this.currentId ? "follow" : "explore";
    this.framing = "home";
    if (!home) this.fly(this.camera.overview());
  }

  zoomBy(factor: number) {
    const to =
      this.pilot === "active"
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
    const { radius } = this.catalog.neighbourhood(star);
    const to = this.camera.focus(star.position, radius);
    const distance = this.camera.target.distanceTo(star.position);
    // Resuming on the same song should keep its planets visible and Back useful.
    const settled = distance < 1e-8 && Math.abs(to.offset.radius - this.camera.distance) < 1e-8;
    if (settled) this.flight = null;
    else {
      if (!automatic || this.pilot !== "active") this.remember();
      this.fly(to, automatic ? Math.min(2450, 1150 + distance * 1700) : 720, automatic);
    }
    this.wheelAt = -Infinity;
    this.anchorId = star.point.id;
    this.framing = "track";
    this.nextStop = this.now() + (this.flight?.duration ?? 0) + TOUR_DWELL_MS;
  }

  locate(id: string) {
    const star = this.catalog.byId.get(id);
    if (!star) return;
    this.interrupt();
    this.approach(star, false);
  }

  // An unmapped song is a temporary gap in the route, not a manual interruption.
  private automaticTarget(preferred?: string) {
    const id = this.mode === "follow" ? this.currentId : (preferred ?? this.anchorId);
    let star = id ? this.catalog.byId.get(id) : undefined;
    if (!star && this.mode === "explore") {
      const { stops } = this.catalog;
      star = stops[Math.floor(Math.random() * stops.length)];
    }
    if (!star) {
      this.flight = null;
      this.anchorId = null;
      if (this.framing !== "home") this.framing = "free";
      this.pilot = "waiting";
      return;
    }
    this.approach(star, true);
    this.pilot = "active";
  }

  startPilot(mode: PilotMode, preferred?: string) {
    if (mode === "explore" && !this.motion) return;
    this.interrupt();
    this.mode = mode;
    this.automaticTarget(preferred);
  }

  togglePilot(preferred?: string) {
    if (this.pilot === "active" || this.pilot === "waiting") this.interrupt();
    else this.startPilot(this.mode, preferred);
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
      const { stops } = this.catalog;
      if (this.mode === "explore" && now >= this.nextStop && stops.length > 1) {
        const index = stops.findIndex(({ point }) => point.id === this.anchorId);
        this.approach(stops[(index + 1) % stops.length], true);
      } else {
        this.camera.rotate(ROTATION_SPEED * delta, 0);
      }
    }
  }
}
