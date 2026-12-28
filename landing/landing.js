// SPDX-License-Identifier: AGPL-3.0-only

const header = document.querySelector("header");
const menuButton = header.querySelector(".menu-toggle");

function setMenu(open) {
  menuButton.setAttribute("aria-expanded", String(open));
}
menuButton.hidden = false;
menuButton.addEventListener("click", () =>
  setMenu(menuButton.getAttribute("aria-expanded") !== "true"),
);
document.addEventListener("click", (event) => {
  if (!menuButton.contains(event.target)) setMenu(false);
});
header.addEventListener("focusout", (event) => {
  if (!header.contains(event.relatedTarget)) setMenu(false);
});
header.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && menuButton.getAttribute("aria-expanded") === "true") {
    setMenu(false);
    menuButton.focus();
  }
});

// One audio element drives every player, including the controls over the phone.
const audio = document.querySelector("#excerpt");
const hero = document.querySelector(".sample");
const mapSample = hero.cloneNode(true);
document.querySelector(".map-sample").append(mapSample);
const device = document.querySelector(".device");
const screenLink = device.querySelector(".phone");
const screenImage = screenLink.querySelector("img");
const phone = hero.cloneNode(true);
device.append(phone);
const stars = [...document.querySelectorAll(".star")];
const art = document.querySelector(".selection");
const players = [hero, mapSample, phone].map((element) => ({
  element,
  button: element.querySelector(".listen"),
  title: element.querySelector(".track span"),
  clock: element.querySelector(".time"),
  seek: element.querySelector("input"),
  error: element.querySelector('[role="status"]'),
}));
let selected = stars[0];
let pendingSeek;
let bufferRequest;

function updatePosition() {
  const duration = Number(selected.dataset.duration);
  const seconds = Math.min(duration, pendingSeek ?? audio.currentTime);
  const elapsed = `0:${String(Math.floor(seconds)).padStart(2, "0")}`;
  for (const { element, clock, seek } of players) {
    seek.value = seconds;
    seek.setAttribute("aria-valuetext", `${seek.value} ${seek.dataset.unit} ${seek.max}`);
    clock.textContent = element === phone ? elapsed : `${elapsed} / 0:${duration}`;
    element.style.setProperty("--progress", `${(seconds / duration) * 100}%`);
  }
}

function updatePlayback() {
  const playing = !audio.paused && !audio.ended;
  for (const { button, title } of players) {
    const action = playing ? button.dataset.pause : button.dataset.play;
    button.classList.toggle("playing", playing);
    button.setAttribute("aria-label", `${action} ${title.textContent}`);
  }
  syncMotion();
}

const reducedMotion = matchMedia("(prefers-reduced-motion: reduce)");
const label = document.querySelector(".label");
const artwork = document.querySelector(".art");
const sky = document.querySelector(".sky");
const levelsUrl = new URL("demo/levels.json", document.currentScript.src);
const visible = new Set();
let levels;
let loadingLevels = false;
let speed = 0;
let angle = 0;
let frame;
let lightTimer;

function syncMotion() {
  const enabled = !reducedMotion.matches && !document.hidden;
  const onMap = enabled && visible.has(sky);
  const onCover = enabled && visible.has(artwork);
  const playing = !audio.paused && !audio.ended && audio.readyState >= 3;
  sky.classList.toggle("moving", onMap);
  art.classList.toggle("playing", onMap && playing);
  if (!onCover) speed = 0;
  if (!onCover || !playing) artwork.style.removeProperty("--light");
  if (!onMap || !playing) sky.style.removeProperty("--light");
  cancelAnimationFrame(frame);
  clearInterval(lightTimer);
  const spinning = onCover && playing;
  if (spinning || (playing && onMap)) {
    syncLight(spinning, onMap);
    lightTimer = setInterval(syncLight, 100, spinning, onMap);
  }
  if (!speed && !spinning) return;

  let previous = performance.now();
  function tick(now) {
    const elapsed = Math.max(0, Math.min(now - previous, 80));
    previous = now;
    speed = spinning ? Math.min(1, speed + elapsed / 800) : Math.max(0, speed - elapsed / 1200);
    if (!speed && !spinning) return;
    angle = (angle + elapsed * speed * 0.09) % 360;
    label.style.rotate = `${12 + angle}deg`;
    frame = requestAnimationFrame(tick);
  }
  frame = requestAnimationFrame(tick);
}

function syncLight(spinning, onMap) {
  // Keep the native audio path intact, even if the optional light data is unavailable.
  if (!loadingLevels) {
    loadingLevels = true;
    fetch(levelsUrl)
      .then((response) => response.json())
      .then((data) => (levels = data))
      .catch(() => {});
  }
  if (!levels) return;
  const track = levels[selected.dataset.audio.split("/").pop()];
  const light = (track?.[Math.floor(audio.currentTime * levels.rate)] ?? 0) / 100;
  if (spinning) artwork.style.setProperty("--light", light);
  if (onMap) sky.style.setProperty("--light", light);
}

const visibility = new IntersectionObserver((entries) => {
  for (const entry of entries) {
    if (entry.isIntersecting) visible.add(entry.target);
    else visible.delete(entry.target);
  }
  syncMotion();
});
visibility.observe(artwork);
visibility.observe(sky);
document.addEventListener("visibilitychange", syncMotion);
reducedMotion.addEventListener("change", syncMotion);
for (const name of ["playing", "waiting", "seeking", "seeked"])
  audio.addEventListener(name, syncMotion);

function showError(error) {
  if (error.name === "AbortError") return;
  for (const { error: status } of players) status.hidden = false;
}

function selectSample(star) {
  if (star === selected) return;
  selected = star;
  bufferRequest?.abort();
  pendingSeek = undefined;
  audio.pause();
  if (audio.src.startsWith("blob:")) URL.revokeObjectURL(audio.src);
  const {
    audio: src,
    cover,
    title,
    artist,
    duration,
    wave,
    screen,
    tone,
    controlsY,
  } = star.dataset;
  audio.src = src;
  screenLink.href = screen;
  screenImage.src = screen;
  screenImage.alt = star.getAttribute("aria-label");
  device.style.setProperty("--controls-y", controlsY || "748");
  device.style.setProperty("--screen-color", star.dataset.background);
  artwork.style.setProperty("--record-color", tone);
  for (const button of stars) button.setAttribute("aria-pressed", String(button === star));
  art.querySelector("img").src = cover;
  art.querySelector("strong").textContent = title;
  art.querySelector("figcaption span").textContent = artist;
  if (!reducedMotion.matches) {
    star
      .querySelector("span")
      .animate(
        { boxShadow: ["0 0 0 0 #ff9465aa", "0 0 0 18px #ff946500"] },
        { duration: 650, easing: "ease-out" },
      );
    art.querySelector(".sleeve").animate(
      [
        { translate: "14% 0", rotate: "2deg", opacity: 0.6 },
        { translate: "0", rotate: "-7deg", opacity: 1 },
      ],
      { duration: 300, easing: "ease-out" },
    );
  }
  for (const player of players) {
    player.title.textContent = `${star.textContent.trim()} · ${title}`;
    player.seek.max = duration;
    player.error.querySelector("a").href = src;
    player.element.style.setProperty(
      "--waveform",
      `url("${new URL(wave, document.baseURI).href}")`,
    );
  }
  updatePlayback();
  updatePosition();
}

function togglePlayback(star) {
  selectSample(star);
  if (!audio.paused) {
    audio.pause();
    return;
  }
  for (const { error } of players) error.hidden = true;
  if (audio.error) audio.load();
  audio.play().catch(showError);
}

async function applySeek() {
  if (pendingSeek === undefined || !audio.readyState || bufferRequest) return;
  const ranges = audio.seekable;
  if (ranges.length && ranges.end(ranges.length - 1) >= pendingSeek) {
    audio.currentTime = pendingSeek;
    pendingSeek = undefined;
    return;
  }
  // Some static preview servers serve the MP3 without HTTP range support.
  if (audio.src.startsWith("blob:")) return;
  bufferRequest = new AbortController();
  try {
    const response = await fetch(audio.src, { signal: bufferRequest.signal });
    if (!response.ok) throw new Error(response.statusText);
    const blob = await response.blob();
    if (bufferRequest.signal.aborted) return;
    const resume = !audio.paused;
    audio.src = URL.createObjectURL(blob);
    audio.load();
    if (resume) await audio.play();
  } catch (error) {
    if (error.name !== "AbortError") {
      showError(error);
      pendingSeek = undefined;
    }
  } finally {
    bufferRequest = undefined;
    applySeek();
  }
}

for (const { element, button, seek } of players) {
  element.hidden = false;
  button.addEventListener("click", () => togglePlayback(selected));
  seek.addEventListener("input", () => {
    const seconds = seek.valueAsNumber;
    pendingSeek = seconds;
    updatePosition();
    if (!audio.readyState) audio.preload = "auto";
    applySeek();
  });
}
for (const button of document.querySelectorAll(".transport [data-step]")) {
  button.addEventListener("click", () => {
    const index = stars.indexOf(selected) + Number(button.dataset.step);
    togglePlayback(stars[(index + stars.length) % stars.length]);
  });
}
for (const star of stars) star.addEventListener("click", () => togglePlayback(star));
audio.addEventListener("canplay", applySeek);
audio.addEventListener("timeupdate", updatePosition);
for (const name of ["play", "pause", "ended"]) audio.addEventListener(name, updatePlayback);
window.addEventListener("pagehide", () => audio.pause());
document.querySelector(".sky").hidden = false;
document.querySelector(".discovery .lead span").hidden = false;
updatePosition();
updatePlayback();

const tourTabList = document.querySelector(".tour-tabs");
const tourTabs = [...tourTabList.querySelectorAll('[role="tab"]')];

function selectTourTab(selectedTab) {
  for (const tab of tourTabs) {
    const isSelected = tab === selectedTab;
    tab.setAttribute("aria-selected", String(isSelected));
    tab.tabIndex = isSelected ? 0 : -1;
    document.getElementById(tab.getAttribute("aria-controls")).hidden = !isSelected;
  }
}

function showLinkedTab() {
  const linked = tourTabs.find(
    (tab) => tab.getAttribute("aria-controls") === location.hash.slice(1),
  );
  if (linked) selectTourTab(linked);
}

selectTourTab(tourTabs[0]);
showLinkedTab();
window.addEventListener("hashchange", showLinkedTab);

// Make the target visible before the browser follows the link into the tour.
document.querySelector('.map-guide a[href="#galaxy"]').addEventListener("click", () => {
  selectTourTab(document.getElementById("galaxy-tab"));
});

for (const tab of tourTabs) {
  tab.addEventListener("click", () => selectTourTab(tab));
}

tourTabList.addEventListener("keydown", (event) => {
  const index = tourTabs.indexOf(event.target);
  const last = tourTabs.length - 1;
  const nextByKey = {
    ArrowRight: index === last ? 0 : index + 1,
    ArrowLeft: index === 0 ? last : index - 1,
    Home: 0,
    End: last,
  };
  if (!Object.hasOwn(nextByKey, event.key)) return;

  event.preventDefault();
  const nextTab = tourTabs[nextByKey[event.key]];
  selectTourTab(nextTab);
  nextTab.focus();
});

tourTabList.hidden = false;

// Keep the other language one click away, even after scrolling without a hash.
const switchLink = document.querySelector("[data-switch]");
const sections = [...document.querySelectorAll("main > section[id]")].reverse();
function syncLanguageLink() {
  const marker = Math.max(header.offsetHeight + 20, innerHeight * 0.3);
  const current = sections.find((section) => section.getBoundingClientRect().top <= marker);
  const atEnd = scrollY + innerHeight >= document.documentElement.scrollHeight - 1;
  let hash = atEnd ? "setup" : current?.id;
  for (const link of header.querySelectorAll('#sections a[href^="#"]')) {
    if (link.hash.slice(1) === hash) link.setAttribute("aria-current", "location");
    else link.removeAttribute("aria-current");
  }
  if (hash === "interface") {
    const panel = document.querySelector(".panel:not([hidden])");
    if (panel.id !== "library") hash = panel.id;
  }
  if (switchLink.hash.slice(1) !== (hash || "")) switchLink.hash = hash || "";
}
syncLanguageLink();
window.addEventListener("scroll", syncLanguageLink, { passive: true });
window.addEventListener("resize", syncLanguageLink);
tourTabList.addEventListener("click", syncLanguageLink);
tourTabList.addEventListener("keydown", syncLanguageLink);

const copyButton = document.querySelector(".copy-button");
const commandBlock = document.querySelector("#setup-commands");
const copyStatus = document.querySelector(".copy-status");

copyButton.hidden = false;
copyButton.addEventListener("click", async () => {
  const copied = await copyCode(commandBlock);
  copyStatus.textContent = copied ? copyStatus.dataset.success : copyStatus.dataset.error;
});
