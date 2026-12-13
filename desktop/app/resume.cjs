// SPDX-License-Identifier: AGPL-3.0-only

const { ipcRenderer } = require("electron");
ipcRenderer.on("caimack:resume", () =>
  window.dispatchEvent(new Event("caimack:resume")),
);
