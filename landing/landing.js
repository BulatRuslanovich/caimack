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

const sample = document.querySelector(".sample");
const audio = sample.querySelector("audio");
const listen = sample.querySelector(".listen");
// The phone screenshot has a play button at the same spot in both locales.
const phoneListen = listen.cloneNode(true);
document.querySelector(".device").append(phoneListen);
const playLabel = listen.getAttribute("aria-label");
const seek = sample.querySelector("input");
const clock = sample.querySelector(".time");
const playbackError = sample.querySelector('[role="status"]');
const record = document.querySelector(".label");
let pendingSeek;
let buffering = false;

function updatePlayback() {
  const playing = !audio.paused && !audio.ended;
  for (const button of [listen, phoneListen]) {
    button.setAttribute("aria-label", playing ? listen.dataset.pause : playLabel);
    button.classList.toggle("playing", playing);
  }
  record.classList.toggle("spinning", playing);
}

function updatePosition() {
  const seconds = Math.min(Number(seek.max), pendingSeek ?? audio.currentTime);
  seek.value = seconds;
  seek.setAttribute("aria-valuetext", `${seek.value} ${seek.dataset.unit}`);
  clock.textContent = `0:${String(Math.floor(seconds)).padStart(2, "0")} / 0:44`;
  sample.style.setProperty("--progress", `${(seconds / seek.max) * 100}%`);
}

async function togglePlayback() {
  if (!audio.paused) {
    audio.pause();
    return;
  }
  playbackError.hidden = true;
  try {
    if (audio.error) audio.load();
    await audio.play();
  } catch (error) {
    if (error.name !== "AbortError") playbackError.hidden = false;
  }
}

listen.addEventListener("click", togglePlayback);
phoneListen.addEventListener("click", togglePlayback);

async function applySeek() {
  if (pendingSeek === undefined || buffering || !audio.readyState) return;
  const ranges = audio.seekable;
  if (ranges.length && ranges.end(ranges.length - 1) >= pendingSeek) {
    audio.currentTime = pendingSeek;
    pendingSeek = undefined;
    return;
  }
  // Static preview servers may serve the entire MP3 without HTTP range support.
  if (audio.src.startsWith("blob:")) return;
  buffering = true;
  try {
    const response = await fetch(audio.src);
    if (!response.ok) throw new Error(response.statusText);
    const blob = await response.blob();
    const resume = !audio.paused;
    audio.src = URL.createObjectURL(blob);
    audio.load();
    if (resume) await audio.play();
  } catch (error) {
    if (error.name !== "AbortError") playbackError.hidden = false;
    pendingSeek = undefined;
  } finally {
    buffering = false;
    applySeek();
  }
}
seek.addEventListener("input", () => {
  pendingSeek = Number(seek.value);
  updatePosition();
  applySeek();
});
audio.addEventListener("canplay", applySeek);
audio.addEventListener("timeupdate", updatePosition);
audio.addEventListener("playing", updatePlayback);
audio.addEventListener("pause", updatePlayback);
audio.addEventListener("ended", updatePlayback);
window.addEventListener("pagehide", () => audio.pause());
sample.hidden = false;
updatePosition();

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

const lightbox = document.querySelector(".lightbox");
const lightboxTitle = document.querySelector("#lightbox-title");
const lightboxView = document.querySelector("#lightbox-view");
const lightboxImage = lightboxView.querySelector("img");
const lightboxStatus = lightboxView.querySelector(".lightbox-status");
const zoomButton = document.querySelector(".zoom-button");
let screenshotLink;

function setZoom(zoomed) {
  if (zoomed) {
    lightboxView.style.setProperty(
      "--zoom-width",
      `${Math.max(lightboxImage.offsetWidth * 2, lightboxImage.naturalWidth)}px`,
    );
  }
  lightboxView.classList.toggle("is-zoomed", zoomed);
  zoomButton.toggleAttribute("data-zoomed", zoomed);
  const label = zoomed ? zoomButton.dataset.fit : zoomButton.dataset.zoom;
  zoomButton.setAttribute("aria-label", label);
  zoomButton.title = label;

  lightboxView.scrollTo({
    left: zoomed ? (lightboxView.scrollWidth - lightboxView.clientWidth) / 2 : 0,
    top: zoomed ? (lightboxView.scrollHeight - lightboxView.clientHeight) / 2 : 0,
    behavior: "instant",
  });
}

function showLightboxImage() {
  lightboxImage.hidden = false;
  lightboxStatus.textContent = "";
  zoomButton.disabled = false;
}

if (typeof lightbox.showModal === "function") {
  lightboxImage.addEventListener("load", showLightboxImage);
  lightboxImage.addEventListener("error", () => {
    lightboxStatus.textContent = lightboxStatus.dataset.error;
  });

  for (const link of document.querySelectorAll("[data-screenshot]")) {
    link.addEventListener("click", (event) => {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;

      event.preventDefault();
      const preview = link.querySelector("img");
      screenshotLink = link;
      lightboxTitle.textContent = link.dataset.lightboxTitle;
      lightboxImage.alt = preview.alt;
      lightboxImage.hidden = true;
      lightboxStatus.textContent = lightboxStatus.dataset.loading;
      zoomButton.disabled = true;
      lightboxImage.src = link.href;
      setZoom(false);
      lightbox.showModal();
      if (lightboxImage.complete && lightboxImage.naturalWidth) showLightboxImage();
    });
  }

  zoomButton.addEventListener("click", () => {
    setZoom(!lightboxView.classList.contains("is-zoomed"));
  });

  let drag;
  lightboxImage.addEventListener("pointerdown", (event) => {
    if (event.pointerType !== "mouse" || event.button !== 0) return;
    if (!lightboxView.classList.contains("is-zoomed")) return;

    drag = {
      x: event.clientX,
      y: event.clientY,
      left: lightboxView.scrollLeft,
      top: lightboxView.scrollTop,
    };
    lightboxImage.setPointerCapture(event.pointerId);
    lightboxView.classList.add("is-panning");
  });

  lightboxImage.addEventListener("pointermove", (event) => {
    if (!drag) return;
    lightboxView.scrollLeft = drag.left + drag.x - event.clientX;
    lightboxView.scrollTop = drag.top + drag.y - event.clientY;
  });

  lightboxImage.addEventListener("lostpointercapture", () => {
    drag = undefined;
    lightboxView.classList.remove("is-panning");
  });

  lightbox.addEventListener("click", (event) => {
    if (event.target.closest("button, img, .lightbox-caption, .lightbox-status")) return;
    if (event.target.closest(".lightbox-view.is-zoomed")) return;
    lightbox.close();
  });

  lightbox.addEventListener("close", () => {
    screenshotLink.focus({ preventScroll: true });
  });
}

const copyButton = document.querySelector(".copy-button");
const commandBlock = document.querySelector("#setup-commands");
const copyStatus = document.querySelector(".copy-status");

function copySelectedCommands() {
  const selection = window.getSelection();
  if (!selection) return false;

  const range = document.createRange();
  range.selectNodeContents(commandBlock);
  selection.removeAllRanges();
  selection.addRange(range);

  try {
    const copied = document.execCommand("copy");
    if (copied) selection.removeAllRanges();
    return copied;
  } catch {
    return false;
  }
}

copyButton.hidden = false;
copyButton.addEventListener("click", async () => {
  let copied;
  try {
    await navigator.clipboard.writeText(commandBlock.textContent);
    copied = true;
  } catch {
    copied = copySelectedCommands();
  }
  copyStatus.textContent = copied ? copyStatus.dataset.success : copyStatus.dataset.error;
});
