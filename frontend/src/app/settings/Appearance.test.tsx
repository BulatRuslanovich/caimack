// SPDX-License-Identifier: AGPL-3.0-only

import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import type { NewYearMode } from "@/lib/themeScript";
import { Appearance } from "./Appearance";

const preferences = vi.hoisted(() => ({ newYearMode: "auto" as NewYearMode }));
vi.mock("@/desktop/runtime", () => ({ isDesktop: false }));
vi.mock("@/lib/theme", async (importOriginal) => ({
  ...(await importOriginal<typeof import("@/lib/theme")>()),
  useNewYearMode: () => preferences.newYearMode,
}));

it.each([
  ["off", false],
  ["on", true],
  ["auto", true],
] as const)("sets the New Year palette availability in %s mode", (mode, offered) => {
  preferences.newYearMode = mode;
  const markup = renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <Appearance />
    </I18nProvider>,
  );

  expect(/<button\b[^>]*\bvalue="new-year"/.test(markup)).toBe(offered);
  expect(markup).toContain('data-colorway-preview="midnight"');
});
