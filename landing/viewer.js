// SPDX-License-Identifier: AGPL-3.0-only

// Enhance ordinary Markdown images and landing-page screenshot links with
// the same keyboard, touch and mouse controls. Keep existing link targets.
(() => {
  const ru = document.documentElement.lang === "ru";
  for (const image of document.querySelectorAll("article img[alt]")) {
    if (!image.alt || image.closest("a")) continue;
    const link = document.createElement("a");
    link.href = image.src;
    link.dataset.screenshot = "";
    link.setAttribute("aria-label", (ru ? "Увеличить — " : "Enlarge — ") + image.alt);
    image.replaceWith(link);
    link.append(image);
  }

  const lightbox = document.createElement("dialog");
  if (!lightbox.showModal) return;
  lightbox.className = "lightbox";
  lightbox.setAttribute("aria-labelledby", "lightbox-title");
  const zoom = ru ? "Увеличить" : "Zoom in";
  const fit = ru ? "Вписать в экран" : "Fit to screen";
  lightbox.innerHTML = `
    <form class="lightbox-top" method="dialog">
      <div class="lightbox-nav" hidden>
        <button type="button" class="lightbox-control" aria-label="${ru ? "Предыдущий снимок" : "Previous screenshot"}">
          <svg class="icon" aria-hidden="true" viewBox="0 0 24 24"><path d="m15 6-6 6 6 6"/></svg>
        </button>
        <span></span>
        <button type="button" class="lightbox-control" aria-label="${ru ? "Следующий снимок" : "Next screenshot"}">
          <svg class="icon" aria-hidden="true" viewBox="0 0 24 24"><path d="m9 6 6 6-6 6"/></svg>
        </button>
      </div>
      <button class="lightbox-control" aria-label="${ru ? "Закрыть" : "Close"}" autofocus>
        <svg class="icon" aria-hidden="true" viewBox="0 0 24 24"><path d="m4 4 16 16M20 4 4 20"/></svg>
      </button>
    </form>
    <div class="lightbox-view" id="lightbox-view" tabindex="0" role="region"
         aria-label="${ru ? "Просмотр изображения" : "Image viewer"}">
      <div class="lightbox-canvas">
        <img alt="" draggable="false" hidden>
        <p class="lightbox-status" role="status"></p>
      </div>
    </div>
    <div class="lightbox-footer">
      <p class="lightbox-caption" id="lightbox-title" aria-live="polite"></p>
      <button class="lightbox-control zoom-button" aria-controls="lightbox-view" disabled>
        <span class="zoom-icon" aria-hidden="true"><span></span></span>
      </button>
    </div>`;
  document.body.append(lightbox);

  const lightboxTitle = document.querySelector("#lightbox-title");
  const lightboxView = document.querySelector("#lightbox-view");
  const lightboxImage = lightboxView.querySelector("img");
  const lightboxStatus = lightboxView.querySelector(".lightbox-status");
  const zoomButton = document.querySelector(".zoom-button");
  const nav = lightbox.querySelector(".lightbox-nav");
  const count = nav.querySelector("span");
  let screenshotLink;
  let gallery = [];
  let index;

  function setZoom(zoomed) {
    if (zoomed) {
      lightboxView.style.setProperty(
        "--zoom-width",
        `${Math.max(lightboxImage.offsetWidth * 2, lightboxImage.naturalWidth)}px`,
      );
    }
    lightboxView.classList.toggle("is-zoomed", zoomed);
    zoomButton.toggleAttribute("data-zoomed", zoomed);
    const label = zoomed ? fit : zoom;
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

  lightboxImage.addEventListener("load", showLightboxImage);
  lightboxImage.addEventListener("error", () => {
    lightboxStatus.textContent = ru
      ? "Не удалось загрузить изображение. Закрой окно и попробуй снова."
      : "Couldn’t load the image. Close the viewer and try again.";
  });

  function showScreenshot(position) {
    index = (position + gallery.length) % gallery.length;
    const link = gallery[index];
    const preview = link.querySelector("img");
    count.textContent = `${index + 1} / ${gallery.length}`;
    lightboxTitle.textContent = link.dataset.lightboxTitle || preview.alt;
    lightboxImage.alt = preview.alt;
    lightboxImage.hidden = true;
    lightboxStatus.textContent = ru ? "Загрузка…" : "Loading…";
    zoomButton.disabled = true;
    lightboxImage.src = link.href;
    setZoom(false);
    if (lightboxImage.complete && lightboxImage.naturalWidth) showLightboxImage();
  }

  for (const link of document.querySelectorAll("[data-screenshot]")) {
    link.addEventListener("click", (event) => {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;

      event.preventDefault();
      screenshotLink = link;
      const group = link.closest("[data-gallery]");
      gallery = group ? [...group.querySelectorAll("[data-screenshot]")] : [link];
      nav.hidden = gallery.length < 2;
      showScreenshot(gallery.indexOf(link));
      lightbox.showModal();
    });
  }

  nav
    .querySelector("button:first-child")
    .addEventListener("click", () => showScreenshot(index - 1));
  nav.querySelector("button:last-child").addEventListener("click", () => showScreenshot(index + 1));
  lightbox.addEventListener("keydown", (event) => {
    if (nav.hidden || lightboxView.classList.contains("is-zoomed")) return;
    if (event.altKey || event.ctrlKey || event.metaKey) return;
    if (event.key !== "ArrowLeft" && event.key !== "ArrowRight") return;
    event.preventDefault();
    showScreenshot(index + (event.key === "ArrowRight" ? 1 : -1));
  });

  // Leave native panning and pinch gestures alone when zoomed.
  let swipe;
  lightboxView.addEventListener(
    "touchstart",
    (event) => {
      swipe =
        !nav.hidden && !lightboxView.classList.contains("is-zoomed") && event.touches.length === 1
          ? event.touches[0]
          : null;
    },
    { passive: true },
  );
  lightboxView.addEventListener("touchend", (event) => {
    if (!swipe) return;
    const dx = event.changedTouches[0].clientX - swipe.clientX;
    const dy = event.changedTouches[0].clientY - swipe.clientY;
    swipe = null;
    if (Math.abs(dx) > Math.max(48, Math.abs(dy) * 1.5)) {
      showScreenshot(index + (dx < 0 ? 1 : -1));
    }
  });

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
    if (event.target.closest("button, img, .lightbox-nav, .lightbox-caption, .lightbox-status"))
      return;
    if (event.target.closest(".lightbox-view.is-zoomed")) return;
    lightbox.close();
  });

  lightbox.addEventListener("close", () => {
    screenshotLink.focus({ preventScroll: true });
  });
})();
