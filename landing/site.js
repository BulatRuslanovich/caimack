// SPDX-License-Identifier: AGPL-3.0-only

// Apply the saved colour scheme before painting either the landing page or a guide.
(() => {
  const key = "caimack-site-theme";
  const system = matchMedia("(prefers-color-scheme: dark)");
  const root = document.documentElement;
  let choice;
  try {
    choice = localStorage.getItem(key);
  } catch {
    // The preference still works for this page when storage is disabled.
  }
  function applyTheme() {
    const dark = choice ? choice === "dark" : system.matches;
    root.dataset.theme = dark ? "dark" : "light";
    document.querySelector('meta[name="theme-color"]').content = dark ? "#191918" : "#f8f7f2";
    document.querySelector(".theme-toggle")?.setAttribute("aria-pressed", String(dark));
  }
  applyTheme();
  system.addEventListener("change", applyTheme);
  window.addEventListener("storage", (event) => {
    if (event.key === key || event.key === null) {
      choice = event.newValue;
      applyTheme();
    }
  });

  document.addEventListener("DOMContentLoaded", () => {
    const toggle = document.querySelector(".theme-toggle");
    toggle.hidden = false;
    applyTheme();
    toggle.addEventListener("click", () => {
      choice = root.dataset.theme === "dark" ? "light" : "dark";
      applyTheme();
      try {
        localStorage.setItem(key, choice);
      } catch {
        // Private browsing can block writes.
      }
    });
  });
})();

async function copyCode(code) {
  try {
    await navigator.clipboard.writeText(code.textContent);
    return true;
  } catch {
    // The local HTTP preview may not have access to the Clipboard API.
    const selection = window.getSelection();
    if (!selection) return false;
    const range = document.createRange();
    range.selectNodeContents(code);
    selection.removeAllRanges();
    selection.addRange(range);
    try {
      if (document.execCommand("copy")) {
        selection.removeAllRanges();
        return true;
      }
    } catch {
      // Leave the text selected for a manual copy.
    }
    return false;
  }
}
