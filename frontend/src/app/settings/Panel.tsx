// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import * as RadioGroup from "@radix-ui/react-radio-group";
import { useId, useSyncExternalStore } from "react";
import { cn } from "@/lib/cn";

const subscribeToHydration = () => () => {};

export function Panel({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="settings-panel">
      <h2 className="settings-section-title">{title}</h2>
      {children}
    </section>
  );
}

export function Choice<T extends string>({
  legend,
  value,
  onChange,
  options,
  trailing,
}: {
  legend: React.ReactNode;
  value: T;
  onChange: (value: T) => void;
  options: { value: T; label: string; hint?: string; preview?: React.ReactNode }[];
  trailing?: React.ReactNode;
}) {
  const previews = options.some((option) => option.preview);
  const legendId = useId();
  const hydrated = useSyncExternalStore(
    subscribeToHydration,
    () => true,
    () => false,
  );

  const controls = (
    <RadioGroup.Root
      aria-labelledby={legendId}
      data-preview={previews}
      className="settings-options gap-1"
      value={value}
      disabled={!hydrated}
      onValueChange={(next) => onChange(next as T)}
    >
      {options.map((option) => (
        <RadioGroup.Item
          key={option.value}
          value={option.value}
          className={cn(
            "settings-option flex cursor-pointer flex-col items-start gap-0.5 rounded-md border border-transparent text-left transition-colors",
            previews ? "p-3" : "px-4 py-2.5",
            "disabled:cursor-wait disabled:opacity-70",
          )}
        >
          {option.preview}
          <span className="font-medium">{option.label}</span>
          {option.hint && <span className="text-xs text-muted-foreground">{option.hint}</span>}
        </RadioGroup.Item>
      ))}
    </RadioGroup.Root>
  );

  return (
    <div className="settings-choice" data-preview={previews}>
      <span id={legendId} className="font-medium">
        {legend}
      </span>
      {trailing === undefined ? (
        controls
      ) : (
        <div className="flex min-w-0 items-center gap-2 [&>.settings-options]:min-w-0 [&>.settings-options]:flex-1">
          {controls}
          {trailing}
        </div>
      )}
    </div>
  );
}
