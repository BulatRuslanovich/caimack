// SPDX-License-Identifier: AGPL-3.0-only

import { afterEach, beforeEach, expect, it, vi } from "vitest";

// Exercise the store without mounting a component; audio and storage remain real code.
vi.mock("react", () => ({
  useSyncExternalStore: (_: unknown, snapshot: () => unknown) => snapshot(),
}));

const parameter = () => ({ value: 0, setTargetAtTime: vi.fn() });
const node = () => ({ connect: vi.fn().mockReturnThis(), disconnect: vi.fn() });
const filterNode = () => ({
  ...node(),
  type: "",
  frequency: parameter(),
  Q: parameter(),
  gain: parameter(),
});
class AudioGraph {
  state: AudioContextState = "running";
  currentTime = 0;
  sampleRate = 48_000;
  destination = node();
  resume = vi.fn().mockResolvedValue(undefined);
  filters: ReturnType<typeof filterNode>[] = [];
  sources: HTMLMediaElement[] = [];
  gain = { ...node(), gain: { ...parameter(), value: 1 } };
  input = { ...node(), gain: parameter() };
  gainsCreated = 0;
  audioWorklet = { addModule: vi.fn().mockResolvedValue(undefined) };
  createGain() {
    return this.gainsCreated++ === 0 ? this.gain : this.input;
  }
  createAnalyser() {
    return { ...node(), fftSize: 0, minDecibels: 0, maxDecibels: 0, smoothingTimeConstant: 0 };
  }
  createBiquadFilter() {
    const filter = filterNode();
    this.filters.push(filter);
    return filter;
  }
  createMediaElementSource(element: HTMLMediaElement) {
    this.sources.push(element);
    return node();
  }
}
let graph: AudioGraph;
const createGraph = vi.fn(() => new AudioGraph());

beforeEach(() => {
  vi.resetModules();
  createGraph.mockClear();
  const saved = new Map<string, string>();
  const events = new EventTarget();
  vi.stubGlobal("window", {
    isSecureContext: true,
    localStorage: {
      getItem: (key: string) => saved.get(key) ?? null,
      setItem: (key: string, value: string) => saved.set(key, value),
    },
    addEventListener: events.addEventListener.bind(events),
    removeEventListener: events.removeEventListener.bind(events),
    dispatchEvent: events.dispatchEvent.bind(events),
  });
  vi.stubGlobal("navigator", { userAgent: "test", platform: "Linux", maxTouchPoints: 0 });
  function TestContext() {
    graph = createGraph();
    return graph;
  }
  TestContext.prototype = AudioGraph.prototype;
  vi.stubGlobal("AudioContext", TestContext);
});
afterEach(() => vi.unstubAllGlobals());

const iphone = {
  userAgent: "Mozilla/5.0 (iPhone) Safari/604.1",
  platform: "iPhone",
  maxTouchPoints: 5,
};

it.each([
  iphone,
  { userAgent: "Mozilla/5.0 (Macintosh) Safari/605.1", platform: "MacIntel", maxTouchPoints: 5 },
])("offers EQ on $platform without routing native audio until enabled", async (device) => {
  const audioSession = { type: "auto" };
  vi.stubGlobal("navigator", { ...device, audioSession });
  vi.stubGlobal("AudioWorkletNode", vi.fn());
  const eq = await import("./equalizer");
  const audio = { paused: true } as HTMLMediaElement;
  const standby = { paused: true } as HTMLMediaElement;
  eq.connectEqualizer([audio, standby]);
  expect(eq.useEqualizer().supported).toBe(true);
  eq.preparePlaybackAudio(audio);
  expect(await eq.prepareVinylScratch()).toBe(false);
  expect(createGraph).not.toHaveBeenCalled();
  expect(audioSession.type).toBe("auto");
  eq.useEqualizer().setEnabled(true);
  expect(audioSession.type).toBe("playback");
  expect(graph.sources).toEqual([audio, standby]);
  eq.useEqualizer().applyPreset("bass");
  expect(graph.filters[0].gain.setTargetAtTime).toHaveBeenLastCalledWith(6, 0, 0.02);
  eq.useEqualizer().setEnabled(false);
  expect(graph.filters[0].gain.setTargetAtTime).toHaveBeenLastCalledWith(0, 0, 0.02);
  eq.connectEqualizer([{ paused: true } as HTMLMediaElement]);
  expect(graph.sources).toHaveLength(2);
});

it("restores saved iOS settings on touch and resumes interrupted playback on return", async () => {
  vi.stubGlobal("navigator", iphone);
  vi.stubGlobal("document", { hidden: false });
  window.localStorage.setItem(
    "music-streaming.equalizer",
    JSON.stringify({ enabled: true, preampDb: -6 }),
  );
  const eq = await import("./equalizer");
  const audio = { paused: false } as HTMLMediaElement;
  const disconnect = eq.connectEqualizer([audio]);
  expect(createGraph).not.toHaveBeenCalled();
  window.dispatchEvent(new Event("pointerup"));
  expect(graph.sources).toEqual([audio]);
  expect(graph.gain.gain.setTargetAtTime).toHaveBeenLastCalledWith(10 ** (-6 / 20), 0, 0.005);
  graph.state = "interrupted";
  window.dispatchEvent(new Event("visibilitychange"));
  expect(graph.resume).toHaveBeenCalledOnce();
  eq.preparePlaybackAudio(audio);
  expect(graph.resume).toHaveBeenCalledTimes(2);
  disconnect();
  window.dispatchEvent(new Event("visibilitychange"));
  expect(graph.resume).toHaveBeenCalledTimes(2);
});

it.each([true, false])(
  "waits for Safari to resume before connecting audio (enabled: %s)",
  async (enabled) => {
    vi.stubGlobal("navigator", iphone);
    const pending = new AudioGraph();
    pending.state = "suspended";
    createGraph.mockReturnValueOnce(pending);
    const eq = await import("./equalizer");
    eq.connectEqualizer([{ paused: false } as HTMLMediaElement]);
    eq.useEqualizer().setEnabled(true);
    expect(graph.sources).toHaveLength(0);
    if (!enabled) eq.useEqualizer().setEnabled(false);
    graph.state = "running";
    await Promise.resolve();
    expect(graph.sources).toHaveLength(enabled ? 1 : 0);
  },
);

it("leaves playback native if Safari rejects the initial resume", async () => {
  vi.stubGlobal("navigator", iphone);
  const blocked = new AudioGraph();
  blocked.state = "suspended";
  blocked.resume.mockRejectedValueOnce(new Error("blocked"));
  createGraph.mockReturnValueOnce(blocked);
  const eq = await import("./equalizer");
  eq.connectEqualizer([{ paused: false } as HTMLMediaElement]);
  eq.useEqualizer().setEnabled(true);
  await vi.waitFor(() => expect(eq.useEqualizer().enabled).toBe(false));
  expect(graph.sources).toHaveLength(0);
});

it("hides EQ when the browser lacks media element sources", async () => {
  vi.stubGlobal("AudioContext", class {});
  const eq = await import("./equalizer");
  expect(eq.useEqualizer().supported).toBe(false);
});

it("uses a separate fast analyser with headroom for fullscreen drum attacks", async () => {
  const { connectEqualizer, useEqualizer, audioAnalyser } = await import("./equalizer");
  connectEqualizer([{} as HTMLMediaElement]);
  useEqualizer().setEnabled(true);
  const ambient = audioAnalyser()!;
  const fast = audioAnalyser("transients")!;
  expect(fast).not.toBe(ambient);
  expect(fast.fftSize).toBe(2048);
  expect(fast.smoothingTimeConstant).toBe(0.12);
  expect(fast.maxDecibels).toBeGreaterThan(ambient.maxDecibels);
  expect(ambient.smoothingTimeConstant).toBe(0.7);
  expect(audioAnalyser("transients")).toBe(fast);
  expect(graph.sources).toHaveLength(1);
  expect(graph.gain.connect).toHaveBeenCalledWith(fast);
});

it("connects every band, applies preamp settings and bypasses processing at unity gain", async () => {
  const { connectEqualizer, useEqualizer, EQ_BANDS } = await import("./equalizer");
  connectEqualizer([{} as HTMLMediaElement]);
  const eq = useEqualizer();
  eq.setEnabled(true);
  expect(graph.filters.map((filter) => filter.frequency.value)).toEqual(EQ_BANDS);
  eq.applyPreset("bass");
  expect(graph.filters[0].gain.setTargetAtTime).toHaveBeenLastCalledWith(6, 0, 0.02);
  expect(graph.gain.gain.setTargetAtTime).toHaveBeenLastCalledWith(10 ** (-6.2 / 20), 0, 0.005);
  eq.setReserve(1.5);
  expect(graph.gain.gain.setTargetAtTime).toHaveBeenLastCalledWith(10 ** (-7.7 / 20), 0, 0.005);
  expect(useEqualizer().overloadRisk).toBe(false);
  eq.setAutoHeadroom(false);
  expect(useEqualizer().overloadRisk).toBe(true);
  eq.setPreamp(3);
  expect(graph.gain.gain.setTargetAtTime).toHaveBeenLastCalledWith(10 ** (3 / 20), 0, 0.02);
  eq.setEnabled(false);
  for (const filter of graph.filters)
    expect(filter.gain.setTargetAtTime).toHaveBeenLastCalledWith(0, 0, 0.02);
  expect(graph.gain.gain.setTargetAtTime).toHaveBeenLastCalledWith(1, 0, 0.02);
});

it("taps the spectrum before or after processing without disconnecting the output", async () => {
  const eq = await import("./equalizer");
  eq.connectEqualizer([{} as HTMLMediaElement]);
  expect(eq.watchSpectrum(false)).toBeNull();
  eq.useEqualizer().setEnabled(true);
  const before = eq.watchSpectrum(false)!;
  const after = eq.watchSpectrum(true)!;
  expect(graph.input.connect).toHaveBeenCalledWith(before.node);
  expect(graph.gain.connect).toHaveBeenCalledWith(after.node);
  before.release();
  after.release();
  expect(graph.input.disconnect).toHaveBeenCalledWith(before.node);
  expect(graph.gain.disconnect).toHaveBeenCalledWith(after.node);
  expect(graph.gain.disconnect).not.toHaveBeenCalledWith();
});

it("attaches replacement player elements exactly once after a session remount", async () => {
  const { connectEqualizer, useEqualizer } = await import("./equalizer");
  const original = {} as HTMLMediaElement;
  const replacement = {} as HTMLMediaElement;
  connectEqualizer([original]);
  useEqualizer().setEnabled(true);
  connectEqualizer([replacement]);
  connectEqualizer([replacement]);
  expect(graph.sources).toEqual([original, replacement]);
});

it("keeps the original playback path connected while scratching and on processor failure", async () => {
  const worklet = {
    ...node(),
    port: { postMessage: vi.fn() },
    onprocessorerror: null as (() => void) | null,
  };
  const constructor = vi.fn(function () {
    return worklet;
  });
  vi.stubGlobal("AudioWorkletNode", constructor);
  const audio = {
    paused: true,
    dataset: { trackId: "track" },
    volume: 0.6,
    muted: false,
  } as unknown as HTMLMediaElement;
  const eq = await import("./equalizer");
  eq.connectEqualizer([audio]);
  eq.preparePlaybackAudio(audio);
  eq.enableVinylScratch(true);
  expect(await eq.prepareVinylScratch()).toBe(true);
  expect(await eq.prepareVinylScratch()).toBe(true);
  expect(constructor).toHaveBeenCalledTimes(1);
  expect(graph.sources).toEqual([audio]);
  expect(worklet.port.postMessage).toHaveBeenCalledWith({ type: "enabled", enabled: true });
  expect(eq.startVinylScratch("track", 12)).toBe(false);
  eq.loadVinylScratchTrack("track", [new Float32Array(128)], 24_000);
  expect(eq.startVinylScratch("other-track", 12)).toBe(false);
  expect(eq.startVinylScratch("track", 12)).toBe(true);
  expect(worklet.port.postMessage).toHaveBeenLastCalledWith({
    type: "start",
    trackId: "track",
    position: 12,
    gain: 0.6,
  });
  eq.moveVinylScratch(11.8, 0.016);
  expect(worklet.port.postMessage).toHaveBeenLastCalledWith({
    type: "move",
    position: 11.8,
    seconds: 0.016,
  });
  eq.endVinylScratch();
  expect(worklet.port.postMessage).toHaveBeenLastCalledWith({ type: "end" });
  eq.enableVinylScratch(false);
  expect(eq.startVinylScratch("track", 12)).toBe(false);
  worklet.onprocessorerror?.();
  expect(worklet.disconnect).toHaveBeenCalledOnce();
  expect(worklet.connect).toHaveBeenCalledWith(graph.input);
  expect(constructor).toHaveBeenCalledWith(graph, "vinyl-deck", {
    numberOfInputs: 0,
    outputChannelCount: [2],
  });
  expect(graph.input.disconnect).not.toHaveBeenCalled();
  expect(graph.input.connect).toHaveBeenCalledOnce();
  expect(graph.input.connect).toHaveBeenCalledWith(graph.filters[0]);
});

it("leaves the dry output connected when loading the scratch processor fails", async () => {
  vi.stubGlobal("AudioWorkletNode", vi.fn());
  const eq = await import("./equalizer");
  eq.connectEqualizer([{} as HTMLMediaElement]);
  eq.useEqualizer().setEnabled(true);
  graph.audioWorklet.addModule.mockRejectedValue(new Error("offline"));
  expect(await eq.prepareVinylScratch()).toBe(false);
  expect(graph.gain.disconnect).not.toHaveBeenCalled();
  expect(eq.startVinylScratch("track", 12)).toBe(false);
});

it("does not initialize Web Audio for scratching on unsupported browsers", async () => {
  vi.stubGlobal("AudioWorkletNode", undefined);
  const eq = await import("./equalizer");
  eq.connectEqualizer([{} as HTMLMediaElement]);
  expect(await eq.prepareVinylScratch()).toBe(false);
  expect(createGraph).not.toHaveBeenCalled();
});

it("attaches both decks once before playback and reuses them for fullscreen analysis", async () => {
  const eq = await import("./equalizer");
  const a = { paused: true } as HTMLMediaElement;
  const b = { paused: true } as HTMLMediaElement;
  eq.connectEqualizer([a, b]);
  eq.preparePlaybackAudio(a);
  expect(graph.sources).toEqual([a, b]);
  eq.preparePlaybackAudio(b);
  expect(eq.audioAnalyser()).not.toBeNull();
  expect(eq.audioAnalyser("transients")).not.toBeNull();
  expect(graph.sources).toEqual([a, b]);
  expect(graph.input.disconnect).not.toHaveBeenCalled();
});

it("does not reroute a native stream already playing when fullscreen opens", async () => {
  vi.stubGlobal(
    "AudioWorkletNode",
    vi.fn(function () {
      return { ...node(), port: { postMessage: vi.fn() } };
    }),
  );
  vi.stubGlobal("navigator", { userActivation: { isActive: true, hasBeenActive: true } });
  const eq = await import("./equalizer");
  const audio = { paused: false } as HTMLMediaElement;
  eq.connectEqualizer([audio]);
  eq.preparePlaybackAudio(audio);
  expect(eq.audioAnalyser()).toBeNull();
  expect(createGraph).not.toHaveBeenCalled();
  expect(await eq.prepareVinylScratch()).toBe(true);
  expect(graph.sources).toHaveLength(0);
  expect(eq.audioAnalyser()).toBeNull();
});
