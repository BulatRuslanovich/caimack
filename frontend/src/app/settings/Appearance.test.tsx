// SPDX-License-Identifier: AGPL-3.0-only

import { renderToStaticMarkup } from "react-dom/server";
import { expect, it, vi } from "vitest";
import { I18nProvider } from "@/contexts/I18nContext";
import { en } from "@/lib/i18n/en";
import type { NewYearMode } from "@/lib/themeScript";
import { Appearance } from "./Appearance";
import { WinterSettings } from "./WinterSettings";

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
] as const)("keeps seasonal controls in the experiment in %s mode", (mode, offered) => {
  preferences.newYearMode = mode;
  const markup = renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <Appearance />
    </I18nProvider>,
  );

  expect(markup).not.toContain('value="new-year"');
  expect(markup).not.toContain(en["settings.newYear"]);
  expect(markup).toContain('data-colorway-preview="midnight"');
  expect(markup).toContain('data-colorway-preview="lagoon"');
  expect(markup).toContain('data-colorway-preview="iris"');
  expect(markup).toContain("Espresso");
  const experiment = renderToStaticMarkup(
    <I18nProvider initialLocale="en" initialDictionary={en}>
      <WinterSettings />
    </I18nProvider>,
  );
  expect(experiment).toContain(en["settings.newYear"]);
  expect(experiment.includes('data-colorway-preview="new-year"')).toBe(offered);
  expect(experiment.includes(en["settings.newYear.intensity"])).toBe(offered);
});
