// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, type CSSProperties } from "react";
import { toast } from "sonner";
import { useAuth } from "@/contexts/AuthContext";
import { useI18n } from "@/contexts/I18nContext";
import { useNowPlaying } from "@/contexts/PlayerContext";
import { queries } from "@/lib/queries";
import { readStored, writeStored } from "@/lib/storage";
import { useGreetingYear, useNewYearActive, useWinter } from "@/lib/theme";
import { useMotionVisibility } from "@/lib/useMotionVisibility";
import { recordedMinutes } from "@/lib/winter";

export function NewYearDecorations() {
  const active = useNewYearActive();
  const winter = useWinter();
  const { reduced, visible } = useMotionVisibility();
  const animated = active && visible && !reduced;

  return (
    <>
      {active && <SeasonalBrand visible={visible} />}
      <div aria-hidden="true" className="new-year-garland" data-twinkle={animated || undefined}>
        {active && winter.garland && <Garland animated={animated} />}
      </div>
      {animated && winter.snow && <Snow festive={winter.level === "festive"} />}
    </>
  );
}

function Garland({ animated }: { animated: boolean }) {
  const { isPlaying } = useNowPlaying();
  const wire = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (!animated || !matchMedia("(hover: hover) and (pointer: fine)").matches) return;
    // The wire stays click-through even when a link scrolls underneath it.
    function swing(event: PointerEvent) {
      if (!wire.current || event.clientY > 36 || event.pointerType !== "mouse") return;
      const segment = wire.current.firstElementChild?.clientWidth;
      if (!segment) return;
      const swag = wire.current.children[Math.floor(event.clientX / segment)];
      if (!swag) return;
      for (const lamp of swag.children) {
        const rect = lamp.getBoundingClientRect();
        if (
          Math.abs(rect.x + rect.width / 2 - event.clientX) > 10 ||
          Math.abs(rect.y - event.clientY) > 15
        )
          continue;
        if (!lamp.getAnimations().length) {
          lamp.animate(
            ["0deg", "-17deg", "12deg", "-5deg", "0deg"].map((angle) => ({
              transform: "rotate(" + angle + ")",
            })),
            { duration: 750, easing: "ease-out" },
          );
        }
      }
    }
    window.addEventListener("pointermove", swing, { passive: true });
    return () => window.removeEventListener("pointermove", swing);
  }, [animated]);
  return (
    <div ref={wire} className="garland-wire" data-wave={(animated && isPlaying) || undefined}>
      {Array.from({ length: 12 }, (_, swag) => (
        <div className="new-year-garland-swag" key={swag}>
          {Array.from({ length: 5 }, (_, bulb) => (
            <span
              className="new-year-garland-bulb"
              key={bulb}
              style={{ "--lamp": swag * 5 + bulb } as CSSProperties}
            />
          ))}
        </div>
      ))}
    </div>
  );
}

function Snow({ festive }: { festive: boolean }) {
  return (
    <div aria-hidden="true" className="new-year-snow">
      {Array.from({ length: festive ? 54 : 33 }, (_, i) => {
        // Fixed spacing and staggered phases keep the distribution stable across renders.
        const x = (i * 37 + 3) % 100;
        return (
          <i
            key={i}
            data-interior={(x > 12 && x < 88) || undefined}
            style={
              {
                left: `${x}%`,
                "--phase": `-${(i * 7.31) % 19}s`,
                "--wind": `${i % 2 ? -1 : 1}`,
                "--density": x > 18 && x < 82 ? 0.32 : 1,
              } as CSSProperties
            }
          />
        );
      })}
    </div>
  );
}

function SeasonalBrand({ visible }: { visible: boolean }) {
  const year = useGreetingYear();
  const { user } = useAuth();
  const { t, locale } = useI18n();
  const client = useQueryClient();
  useEffect(() => {
    const icon = document.createElement("link");
    icon.rel = "icon";
    icon.type = "image/svg+xml";
    icon.href = "/seasonal/mark.svg";
    document.head.append(icon);
    return () => icon.remove();
  }, []);
  useEffect(() => {
    if (!visible || !user || year === null) return;
    const key = `music-streaming.greeting.${user.id}`;
    if (readStored(key) === String(year)) return;
    let cancelled = false;
    const greet = (minutes: number) => {
      if (cancelled || readStored(key) === String(year)) return;
      writeStored(key, String(year));
      toast(t("settings.newYear.greeting", { name: user.username }), {
        id: key,
        className: "winter-greeting",
        duration: 8000,
        description: minutes
          ? t("settings.newYear.minutes", {
              year: String(year),
              minutes: minutes.toLocaleString(locale),
            })
          : undefined,
      });
    };
    void client.fetchQuery({ ...queries.listeningStats(), retry: false }).then(
      (data) => greet(recordedMinutes(data.weeks, year)),
      () => greet(0),
    );
    return () => {
      cancelled = true;
    };
  }, [user, client, t, locale, year, visible]);
  return null;
}
