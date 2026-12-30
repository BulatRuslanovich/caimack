// SPDX-License-Identifier: AGPL-3.0-only

import { useSyncExternalStore } from "react";
import { readStoredJson, writeStored } from "@/lib/storage";
import { EQ_Q, equalizerResponse, filterType } from "./equalizer-response";
import {
  EQ_BANDS,
  EQ_PRESETS,
  DEFAULT_EQUALIZER,
  clampGain,
  clampReserve,
  equalizerState,
  effectivePreamp,
  type EqualizerState,
  type EqualizerPreset,
} from "./equalizer-model";
export {
  EQ_BANDS,
  EQ_LIMIT_DB,
  EQ_STEP_DB,
  EQ_RESERVE_MAX_DB,
  EQ_PRESETS,
  type EqualizerPreset,
} from "./equalizer-model";

const STORAGE_KEY = "music-streaming.equalizer";

const OFF = DEFAULT_EQUALIZER;

function readState(): EqualizerState {
  return equalizerState(readStoredJson(STORAGE_KEY));
}

let state: EqualizerState = OFF;
let loaded = false;
const listeners = new Set<() => void>();

function current(): EqualizerState {
  if (!loaded && typeof window !== "undefined") {
    state = readState();
    loaded = true;
  }
  return state;
}

function update(next: EqualizerState): void {
  if (state === next) return;
  state = next;
  writeStored(STORAGE_KEY, JSON.stringify(next));
  apply();
  for (const listener of listeners) listener();
}

function equalizerSupported(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof AudioContext === "function" &&
    typeof AudioContext.prototype.createMediaElementSource === "function" &&
    typeof AudioContext.prototype.createBiquadFilter === "function" &&
    typeof AudioContext.prototype.createGain === "function"
  );
}

function isIOS(): boolean {
  return (
    /iPad|iPhone|iPod/.test(navigator.userAgent) ||
    (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1)
  );
}

let context: AudioContext | null = null;
let filters: BiquadFilterNode[] = [];
let preamp: GainNode | null = null;
let inputMix: GainNode | null = null;
let analyser: AnalyserNode | null = null;
let transientAnalyser: AnalyserNode | null = null;
let scratch: AudioWorkletNode | null = null;
let scratchLoading: Promise<boolean> | null = null;
let scratchEnabled = false;
let scratchTrackId: string | null = null;

const ANALYSER_BIN_HZ = 12;
let elements: HTMLMediaElement[] = [];
const attached = new WeakSet<HTMLMediaElement>();

function resumePlaybackAudio(): void {
  if (context?.state === "suspended" || context?.state === "interrupted") {
    void context.resume().catch(() => {});
  }
}

function configureIOSPlayback(): void {
  try {
    const { audioSession } = navigator as Navigator & { audioSession?: { type: string } };
    if (audioSession) audioSession.type = "playback";
  } catch {
    // Audio Session is optional, even when Web Audio is available.
  }
}

function attachMediaElements(): void {
  if (!context || !inputMix) return;
  for (const element of elements) {
    if (attached.has(element)) continue;
    context.createMediaElementSource(element).connect(inputMix);
    attached.add(element);
  }
}

function ensureGraph(attachMedia = true): void {
  if (!equalizerSupported() || elements.length === 0) return;
  // A media element cannot be detached from Web Audio. Keep iOS playback
  // native until the listener opts in, including after a player remount.
  const ios = isIOS();
  if (!current().enabled && ios) return;

  if (!context) {
    if (ios) configureIOSPlayback();
    context = new AudioContext();
    filters = EQ_BANDS.map((frequency, band) => {
      const filter = context!.createBiquadFilter();
      filter.type = filterType(band);
      filter.frequency.value = frequency;
      filter.Q.value = EQ_Q;
      return filter;
    });
    preamp = context.createGain();
    inputMix = context.createGain();
    inputMix.connect(filters[0]);

    for (let band = 1; band < filters.length; band++) filters[band - 1].connect(filters[band]);
    filters[filters.length - 1].connect(preamp).connect(context.destination);
    for (const listener of listeners) listener();
  }

  apply();
  if (ios && context.state !== "running") {
    // Safari can defer resume until a tap. Do not silence a playing track
    // by routing it into a suspended context while waiting for permission.
    void context
      .resume()
      .then(() => {
        if (attachMedia && current().enabled && context?.state === "running") attachMediaElements();
      })
      .catch(disableEqualizer);
    return;
  }
  if (attachMedia) attachMediaElements();
  resumePlaybackAudio();
}

function disableEqualizer(): void {
  if (current().enabled) update({ ...current(), enabled: false });
}

function connectPlaybackAudio(): void {
  try {
    ensureGraph();
  } catch {
    // A browser may refuse a new context. Keep native playback available.
    disableEqualizer();
  }
}

// Moving an already playing element to Web Audio can interrupt its output.
// Attach both decks before the first local play, never when the artwork opens.
export function preparePlaybackAudio(element: HTMLMediaElement): void {
  if (!elements.includes(element) || !equalizerSupported()) return;
  if (attached.has(element)) {
    resumePlaybackAudio();
    return;
  }
  if (navigator.userActivation && !navigator.userActivation.hasBeenActive) return;
  if (elements.some((media) => !media.paused)) return;
  connectPlaybackAudio();
}

function vinylScratchSupported(): boolean {
  return (
    equalizerSupported() &&
    !isIOS() &&
    typeof AudioWorkletNode !== "undefined" &&
    window.isSecureContext
  );
}

export function prepareVinylScratch(): Promise<boolean> {
  if (!vinylScratchSupported()) return Promise.resolve(false);
  if (scratch) {
    void context?.resume().catch(() => {});
    return Promise.resolve(true);
  }
  if (scratchLoading) return scratchLoading;
  if (!context) ensureGraph(false);
  const graph = context;
  const input = inputMix;
  if (!graph?.audioWorklet || !input) return Promise.resolve(false);

  scratchLoading = graph.audioWorklet
    .addModule("/audio/vinyl-deck.js")
    .then(() => {
      // holdScrub pauses the media element. Mix the decoded scratch as a
      // separate source so loading or losing the processor never cuts the song.
      const node = new AudioWorkletNode(graph, "vinyl-deck", {
        numberOfInputs: 0,
        outputChannelCount: [2],
      });
      node.connect(input);
      scratch = node;
      node.port.postMessage({ type: "enabled", enabled: scratchEnabled });
      node.onprocessorerror = () => {
        node.disconnect();
        scratch = null;
        scratchTrackId = null;
        scratchLoading = null;
      };
      return true;
    })
    .catch(() => {
      scratchLoading = null;
      return false;
    });
  return scratchLoading;
}

export function enableVinylScratch(enabled: boolean): void {
  scratchEnabled = enabled;
  if (!enabled) scratchTrackId = null;
  scratch?.port.postMessage({ type: "enabled", enabled });
}

export function loadVinylScratchTrack(
  trackId: string,
  channels: Float32Array[],
  sampleRate: number,
): void {
  if (!scratch || !scratchEnabled) return;
  scratch.port.postMessage(
    { type: "load", trackId, channels, sampleRate },
    channels.map((channel) => channel.buffer),
  );
  scratchTrackId = trackId;
}

export function unloadVinylScratchTrack(): void {
  scratchTrackId = null;
  scratch?.port.postMessage({ type: "unload" });
}

export function startVinylScratch(trackId: string, position: number): boolean {
  if (!scratch || !scratchEnabled || scratchTrackId !== trackId) return false;
  const audio = elements.find((element) => element.dataset.trackId === trackId);
  if (!audio || audio.muted) return false;
  void context?.resume().catch(() => {});
  scratch.port.postMessage({ type: "start", trackId, position, gain: audio.volume });
  return true;
}

export function moveVinylScratch(position: number, seconds: number): void {
  scratch?.port.postMessage({ type: "move", position, seconds });
}

export function endVinylScratch(): void {
  scratch?.port.postMessage({ type: "end" });
}

export function resetVinylScratch(): void {
  scratch?.port.postMessage({ type: "reset" });
}

function apply(): void {
  if (!context || !preamp) return;

  const gains = state.enabled ? state.gains : EQ_PRESETS.flat;
  gains.forEach((gain, band) =>
    filters[band].gain.setTargetAtTime(gain, context!.currentTime, 0.02),
  );

  const target = 10 ** (effectivePreamp(state, context.sampleRate) / 20);
  // Reduce gain before the boosted bands settle, release it more gently.
  const time =
    state.autoHeadroom && state.enabled ? (target < preamp.gain.value ? 0.005 : 0.04) : 0.02;
  preamp.gain.setTargetAtTime(target, context.currentTime, time);
}

// A settings-only analyser must not change the smoothing or FFT used by artwork.
export function watchSpectrum(after: boolean) {
  const source = after ? preamp : inputMix;
  if (!context || !source || !elements.some((media) => attached.has(media))) return null;
  const node = context.createAnalyser();
  node.fftSize = 4096;
  node.smoothingTimeConstant = 0.72;
  source.connect(node);
  return { node, release: () => source.disconnect(node) };
}

export function audioAnalyser(profile: "ambient" | "transients" = "ambient"): AnalyserNode | null {
  if (!equalizerSupported() || elements.length === 0) return null;

  if (!context || !elements.some((media) => attached.has(media))) return null;

  let selected = profile === "transients" ? transientAnalyser : analyser;
  if (!selected && context && preamp) {
    selected = context.createAnalyser();
    selected.fftSize =
      profile === "transients"
        ? 2048
        : Math.min(32_768, 2 ** Math.ceil(Math.log2(context.sampleRate / ANALYSER_BIN_HZ)));
    selected.minDecibels = -85;
    // Short windows and spare headroom preserve attacks in dense recordings.
    selected.maxDecibels = profile === "transients" ? -6 : -22;
    selected.smoothingTimeConstant = profile === "transients" ? 0.12 : 0.7;
    preamp.connect(selected);
    if (profile === "transients") transientAnalyser = selected;
    else analyser = selected;
  }

  return selected;
}

export function connectEqualizer(media: HTMLMediaElement[]): () => void {
  elements = media;

  if (context) connectPlaybackAudio();
  const resumeIfPlaying = () => {
    if (elements.some((element) => attached.has(element) && !element.paused)) {
      resumePlaybackAudio();
    }
  };
  const onGesture = () => {
    if (current().enabled && elements.some((element) => !attached.has(element))) {
      connectPlaybackAudio();
    } else resumeIfPlaying();
  };
  const onVisible = () => {
    if (!document.hidden) resumeIfPlaying();
  };
  const pointerEvent = isIOS() ? "pointerup" : "pointerdown";
  window.addEventListener(pointerEvent, onGesture, true);
  window.addEventListener("keydown", onGesture, true);
  window.addEventListener("visibilitychange", onVisible);
  return () => {
    window.removeEventListener(pointerEvent, onGesture, true);
    window.removeEventListener("keydown", onGesture, true);
    window.removeEventListener("visibilitychange", onVisible);
    if (elements === media) elements = [];
  };
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

const noop = () => () => {};
const defaultRate = () => 48_000;
const outputRate = () => context?.sampleRate ?? defaultRate();

export function useEqualizer() {
  const snapshot = useSyncExternalStore(subscribe, current, () => OFF);
  const supported = useSyncExternalStore(noop, equalizerSupported, () => false);
  const sampleRate = useSyncExternalStore(subscribe, outputRate, defaultRate);
  const response = equalizerResponse(snapshot.gains, sampleRate);
  const effectivePreampDb = effectivePreamp(snapshot, sampleRate);

  const preset = (Object.keys(EQ_PRESETS) as EqualizerPreset[]).find((name) =>
    EQ_PRESETS[name].every((gain, band) => gain === snapshot.gains[band]),
  );

  return {
    ...snapshot,
    response,
    effectivePreampDb,
    overloadRisk: snapshot.enabled && response.peakDb + effectivePreampDb > 0,
    supported,
    preset,
    setEnabled(enabled: boolean) {
      update({ ...current(), enabled });
      if (enabled) connectPlaybackAudio();
    },
    setGain(band: number, gain: number) {
      if (current().gains[band] === clampGain(gain)) return;
      update({
        ...current(),
        gains: current().gains.map((value, index) => (index === band ? clampGain(gain) : value)),
      });
    },
    applyPreset(name: EqualizerPreset) {
      update({ ...current(), gains: EQ_PRESETS[name] });
    },
    setPreamp(preampDb: number) {
      update({ ...current(), preampDb: clampGain(preampDb) });
    },
    setAutoHeadroom(autoHeadroom: boolean) {
      update({ ...current(), autoHeadroom });
    },
    setReserve(reserveDb: number) {
      update({ ...current(), reserveDb: clampReserve(reserveDb) });
    },
    reset() {
      update({ ...DEFAULT_EQUALIZER, enabled: current().enabled });
    },
  };
}
