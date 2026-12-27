// SPDX-License-Identifier: AGPL-3.0-only

// Paint the dense field once per size. Only a few foreground stars twinkle.
(() => {
  const sky = document.querySelector(".sky canvas");
  const ctx = sky.getContext("2d");
  if (!ctx) return;

  // Centre, spread along both axes, rotation and colour for each stellar cloud.
  const clouds = [
    [0.24, 0.27, 0.25, 0.13, -0.51, "84,132,244"],
    [0.69, 0.2, 0.26, 0.115, 0.48, "130,109,245"],
    [0.77, 0.72, 0.28, 0.14, -0.83, "91,124,251"],
    [0.22, 0.72, 0.27, 0.12, -0.45, "239,118,65"],
    [0.48, 0.48, 0.39, 0.165, -0.62, "88,95,246"],
  ];

  function glow(x, y, radius, color, alpha) {
    const gradient = ctx.createRadialGradient(x, y, 0, x, y, radius);
    gradient.addColorStop(0, `rgba(${color},${alpha})`);
    gradient.addColorStop(0.38, `rgba(${color},${alpha * 0.38})`);
    gradient.addColorStop(1, `rgba(${color},0)`);
    ctx.fillStyle = gradient;
    ctx.fillRect(x - radius, y - radius, 2 * radius, 2 * radius);
  }

  function paint() {
    const { offsetWidth: width, offsetHeight: height } = sky;
    if (!width || !height) return;
    const field = sky.parentElement.getBoundingClientRect();
    const scale = Math.min(field.width, field.height);
    const density = Math.min(2, window.devicePixelRatio || 1);
    sky.width = Math.round(width * density);
    sky.height = Math.round(height * density);
    ctx.scale(density, density);
    ctx.globalCompositeOperation = "lighter";
    let seed = 120718;
    function random() {
      seed = (Math.imul(1664525, seed) + 1013904223) >>> 0;
      return seed / 4294967296;
    }
    const bell = () => (random() + random() + random() + random() - 2) * 1.72;
    for (let i = 0; i < width * height * 0.005; i++) {
      const power = random() ** 5;
      const size = 0.35 + random() * 0.8 + power * 0.6;
      ctx.fillStyle = `rgba(204,214,255,${0.1 + power * 0.65})`;
      ctx.fillRect(random() * width, random() * height, size, size);
    }
    for (const [x, y, a, b, angle, color] of clouds) {
      ctx.save();
      ctx.translate(x * field.width - sky.offsetLeft, y * field.height - sky.offsetTop);
      ctx.rotate(angle);
      const radius = scale * a;
      ctx.save();
      ctx.scale(1, b / a);
      glow(0, 0, radius * 2.7, color, 0.18);
      for (let i = 0; i < 42; i++) {
        const dx = bell() * 0.77 * radius;
        const dy = (Math.sin(dx * 0.022) * 0.28 + bell() * 0.43) * radius;
        glow(dx, dy, radius * (0.14 + random() * 0.64), color, 0.016 + random() * 0.038);
      }
      ctx.restore();
      for (let i = 0; i < 2200; i++) {
        const dx = bell() * 0.84 * radius;
        const dy = (bell() * 0.61 + Math.sin(dx * 0.023) * 0.29) * b * scale;
        const power = random() ** 7;
        const size = (0.22 + random() * 0.8 + power) * Math.min(1, scale / 380 + 0.15);
        const hue = random() < 0.58 ? color : "215,221,255";
        ctx.fillStyle = `rgba(${hue},${0.1 + random() * 0.44 + power * 0.32})`;
        ctx.fillRect(dx, dy, size, size);
        if (power > 0.94) {
          glow(dx, dy, 2 + random() * 5, color, 0.63);
          ctx.fillStyle = "rgba(240,240,255,.92)";
          ctx.beginPath();
          ctx.arc(dx, dy, 0.65 + random() * 0.7, 0, Math.PI * 2);
          ctx.fill();
        }
      }
      ctx.restore();
    }
  }

  const field = sky.parentElement;
  const dust = document.createElement("div");
  dust.className = "dust";
  dust.setAttribute("aria-hidden", "true");
  for (let i = 1; i <= 24; i++) {
    const point = document.createElement("i");
    point.style.left = `${(i * 61.8) % 100}%`;
    point.style.top = `${(i * i * 7.3) % 100}%`;
    point.style.animationDuration = `${3 + (i % 7) * 0.7}s`;
    point.style.animationDelay = `-${i}s`;
    dust.append(point);
  }
  sky.after(dust);
  field.addEventListener("pointermove", (event) => {
    if (event.pointerType !== "mouse" || !field.classList.contains("moving")) return;
    const rect = field.getBoundingClientRect();
    const x = (event.clientX - rect.left) / rect.width - 0.5;
    const y = (event.clientY - rect.top) / rect.height - 0.5;
    dust.style.translate = `${x * 22}px ${y * 16}px`;
  });
  field.addEventListener("pointerleave", () => dust.style.removeProperty("translate"));

  let pending;
  new ResizeObserver(() => {
    cancelAnimationFrame(pending);
    pending = requestAnimationFrame(paint);
  }).observe(sky);
})();
