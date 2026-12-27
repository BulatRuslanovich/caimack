// SPDX-License-Identifier: AGPL-3.0-only

// Caimack serves AAC variants without alternate audio or subtitle tracks.
// The light entry point shares these exports but ships no declarations.
declare module "hls.js/light" {
  export { default, ErrorTypes, Events, LoadStats } from "hls.js";
}
