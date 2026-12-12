// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { EyeIcon, EyeOffIcon } from "lucide-react";
import { useId, useState, type ComponentProps, type ReactNode } from "react";
import {
  Controller,
  type Control,
  type FieldPath,
  type FieldValues,
  type UseFormRegisterReturn,
} from "react-hook-form";
import { cn } from "@/lib/cn";
import { useT } from "@/contexts/I18nContext";
import { Checkbox } from "./checkbox";

const labelClass = "text-sm leading-none font-medium text-muted-foreground select-none";

const controlClass = cn(
  "flex w-full rounded-md border border-control-border bg-card px-3 py-2 text-base transition-colors focus-visible:border-primary focus-visible:outline-primary",
  "placeholder:text-faint",
  "autofill:shadow-[inset_0_0_0_100px_var(--surface-raised)] autofill:[-webkit-text-fill-color:var(--foreground)]",
  "aria-invalid:border-destructive",
  "disabled:cursor-not-allowed disabled:opacity-50",
);

interface FieldProps {
  id?: string;
  label?: ReactNode;
  hint?: ReactNode;
  error?: string;
  registration: UseFormRegisterReturn;
  className?: string;
}

function Field({
  id,
  label,
  hint,
  error,
  className,
  children,
}: Omit<FieldProps, "registration"> & { children: (id: string) => ReactNode }) {
  const generated = useId();
  const fieldId = id ?? generated;

  return (
    <div className={cn("flex flex-col gap-1.5", className)}>
      {label && (
        <label htmlFor={fieldId} className={labelClass}>
          {label}
        </label>
      )}
      {children(fieldId)}
      {error ? (
        <p className="text-sm text-destructive">{error}</p>
      ) : (
        hint && <p className="text-sm text-muted-foreground">{hint}</p>
      )}
    </div>
  );
}

export function TextField({
  id,
  label,
  hint,
  error,
  registration,
  className,
  ...props
}: Omit<ComponentProps<"input">, "name" | "id"> & FieldProps) {
  const t = useT();
  const [revealed, setRevealed] = useState(false);
  const secret = props.type === "password";

  return (
    <Field id={id} label={label} hint={hint} error={error} className={className}>
      {(fieldId) => {
        const input = (
          <input
            id={fieldId}
            aria-invalid={error ? true : undefined}
            className={cn(controlClass, "h-11", secret && "pr-11 [&::-ms-reveal]:hidden")}
            {...registration}
            {...props}
            type={secret && revealed ? "text" : props.type}
          />
        );

        if (!secret) return input;

        return (
          <div className="relative">
            {input}
            <button
              type="button"
              onClick={() => setRevealed((shown) => !shown)}
              aria-label={revealed ? t("field.hidePassword") : t("field.showPassword")}
              aria-pressed={revealed}
              aria-controls={fieldId}
              disabled={props.disabled}
              className="absolute inset-y-0 right-0 grid w-10 place-items-center rounded-r-md text-muted-foreground transition-colors hover:text-foreground focus-visible:text-foreground focus-visible:-outline-offset-2 disabled:opacity-50"
            >
              {revealed ? <EyeOffIcon size={18} /> : <EyeIcon size={18} />}
            </button>
          </div>
        );
      }}
    </Field>
  );
}

export function TextAreaField({
  id,
  label,
  hint,
  error,
  registration,
  className,
  ...props
}: Omit<ComponentProps<"textarea">, "name" | "id"> & FieldProps) {
  return (
    <Field id={id} label={label} hint={hint} error={error} className={className}>
      {(fieldId) => (
        <textarea
          id={fieldId}
          aria-invalid={error ? true : undefined}
          className={controlClass}
          {...registration}
          {...props}
        />
      )}
    </Field>
  );
}

export function CheckboxField<T extends FieldValues>({
  control,
  name,
  label,
  hint,
}: {
  control: Control<T>;
  name: FieldPath<T>;
  label: ReactNode;
  hint?: ReactNode;
}) {
  const id = useId();

  return (
    <div className="flex flex-col gap-1.5">
      <div className="flex items-center gap-2.5">
        <Controller
          control={control}
          name={name}
          render={({ field }) => (
            <Checkbox
              id={id}
              checked={Boolean(field.value)}
              onCheckedChange={(checked) => field.onChange(checked === true)}
              onBlur={field.onBlur}
              ref={field.ref}
            />
          )}
        />
        <label htmlFor={id} className={cn(labelClass, "font-normal text-foreground")}>
          {label}
        </label>
      </div>
      {hint && <p className="text-sm text-muted-foreground">{hint}</p>}
    </div>
  );
}
