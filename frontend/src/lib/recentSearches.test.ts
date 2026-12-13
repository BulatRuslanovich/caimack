// SPDX-License-Identifier: AGPL-3.0-only

import { expect, it, vi } from "vitest";
import { rememberSearch } from "./recentSearches";
import { readStoredJson, writeStored } from "./storage";

vi.mock("./storage", () => ({ readStoredJson: vi.fn(), writeStored: vi.fn() }));

it("retains stored searches when a result is opened before the history is mounted", () => {
  vi.mocked(readStoredJson).mockReturnValue(["First", "Second"]);
  rememberSearch("third");
  rememberSearch("FIRST");
  expect(writeStored).toHaveBeenLastCalledWith(
    "music-streaming.recent-searches",
    JSON.stringify(["FIRST", "third", "Second"]),
  );
});
