// SPDX-License-Identifier: AGPL-3.0-only

import { easeInOut, type Spot } from "@/lib/libraryMap";
import { MathUtils, PerspectiveCamera, Spherical, Vector3 } from "three";
import {
  fitGalaxy,
  GALAXY_FOV,
  galaxyProjector,
  MAP_RIGHT,
  MAP_TILT,
  MAP_UP,
  MAX_DISTANCE,
  MIN_DISTANCE,
} from "./galaxyMath";

export interface CameraView {
  target: Vector3;
  offset: Spherical;
}

export interface Flight {
  from: CameraView;
  to: CameraView;
  start: number;
  duration: number;
  curved: boolean;
}

const TURN = Math.PI * 2;
const POLE_MARGIN = 0.025;

/** Automatic flights and their luminous trail share this quadratic arc. */
export function flightPoint(from: Vector3, to: Vector3, t: number, out = new Vector3()) {
  return out
    .subVectors(to, from)
    .cross(MAP_TILT)
    .multiplyScalar(0.52 * t * (1 - t))
    .addScaledVector(from, 1 - t)
    .addScaledVector(to, t);
}

/** Lift the camera between distant stars without zooming out on a local hop. */
export function flightView(
  from: CameraView,
  to: CameraView,
  share: number,
  curved = false,
): CameraView {
  const t = easeInOut(share);
  const a = from.offset;
  const b = to.offset;
  const delta = b.theta - a.theta;
  const lift = Math.max(0, from.target.distanceTo(to.target) * 1.1 - Math.max(a.radius, b.radius));
  return {
    target: curved
      ? flightPoint(from.target, to.target, t)
      : from.target.clone().lerp(to.target, t),
    offset: new Spherical(
      a.radius * (b.radius / a.radius) ** t + lift * (4 * t * (1 - t)),
      MathUtils.lerp(a.phi, b.phi, t),
      a.theta + (delta - TURN * Math.round(delta / TURN)) * t,
    ),
  };
}

export class GalaxyCamera {
  readonly lens = new PerspectiveCamera(GALAXY_FOV, 1, 0.006, 40);
  readonly target = new Vector3();
  private readonly offset = new Spherical().setFromVector3(MAP_TILT);
  private width = 1;
  private height = 1;
  private maxDistance = MAX_DISTANCE;
  private home = this.snapshot();

  get distance() {
    return this.offset.radius;
  }

  get zoom() {
    return this.home.offset.radius / this.distance;
  }

  get focalLength() {
    return this.height / (2 * Math.tan(MathUtils.degToRad(this.lens.fov / 2)));
  }

  snapshot(): CameraView {
    return { target: this.target.clone(), offset: this.offset.clone() };
  }

  overview(): CameraView {
    return { target: this.home.target.clone(), offset: this.home.offset.clone() };
  }

  resize(width: number, height: number, centre: Vector3, positions: readonly Vector3[]) {
    this.width = width;
    this.height = height;
    this.lens.aspect = width / height;
    this.lens.updateProjectionMatrix();
    // Fit the projected cloud, including its depth, rather than a mostly empty sphere.
    const horizontal = this.focalLength / (width * 0.42);
    const vertical = this.focalLength / (height * 0.39);
    const relative = new Vector3();
    let distance = fitGalaxy(0, this.lens.aspect);
    for (const point of positions) {
      relative.subVectors(point, centre);
      distance = Math.max(
        distance,
        relative.dot(MAP_TILT) +
          Math.max(
            Math.abs(relative.dot(MAP_RIGHT)) * horizontal,
            Math.abs(relative.dot(MAP_UP)) * vertical,
          ),
      );
    }
    this.maxDistance = Math.max(MAX_DISTANCE, distance);
    this.home = {
      target: centre.clone(),
      offset: new Spherical().setFromVector3(MAP_TILT.clone().multiplyScalar(distance)),
    };
  }

  focus(target: Vector3, neighbourhoodRadius: number): CameraView {
    const offset = this.offset.clone();
    // Keep a handful of neighbours on screen in both dense and sparse regions.
    const span = Math.min(this.width, this.height) * 0.23;
    offset.radius = MathUtils.clamp(
      (neighbourhoodRadius * this.focalLength) / span,
      0.085,
      Math.min(0.55, this.home.offset.radius * 0.62),
    );
    return { target: target.clone(), offset };
  }

  private update() {
    this.offset.radius = MathUtils.clamp(this.distance, MIN_DISTANCE, this.maxDistance);
    this.lens.position.setFromSpherical(this.offset).add(this.target);
    this.lens.lookAt(this.target);
    this.lens.updateMatrixWorld();
  }

  apply(view: CameraView) {
    this.target.copy(view.target);
    this.offset.copy(view.offset);
    this.update();
  }

  project() {
    return galaxyProjector(this.lens, this.width, this.height);
  }

  translate(local: Vector3) {
    this.target.add(local.applyQuaternion(this.lens.quaternion));
    this.update();
  }

  pan(dx: number, dy: number) {
    this.translate(new Vector3(-dx, dy, 0).multiplyScalar(this.distance / this.focalLength));
  }

  rotate(horizontal: number, vertical: number, pivot?: Vector3) {
    // Preserve the pivot's coordinates in camera space, even for an off-centre pick.
    const relative = pivot && this.lens.worldToLocal(pivot.clone());
    this.offset.theta = (this.offset.theta + horizontal) % TURN;
    this.offset.phi = MathUtils.clamp(
      this.offset.phi + vertical,
      POLE_MARGIN,
      Math.PI - POLE_MARGIN,
    );
    this.update();
    if (pivot && relative) {
      this.target.add(pivot.clone().sub(this.lens.localToWorld(relative)));
      this.update();
    }
  }

  zoomAt(factor: number, at: Spot, star?: Vector3) {
    const scale = this.distance / this.focalLength;
    const anchor =
      star ??
      new Vector3(at.x - this.width / 2, this.height / 2 - at.y, 0)
        .multiplyScalar(scale)
        .applyQuaternion(this.lens.quaternion)
        .add(this.target);
    const distance = MathUtils.clamp(this.distance / factor, MIN_DISTANCE, this.maxDistance);
    this.target.lerp(anchor, 1 - distance / this.distance);
    this.offset.radius = distance;
    this.update();
  }
}
