// SPDX-License-Identifier: AGPL-3.0-only

"use client";

import { ApiError } from "@/lib/http";
import { zodResolver } from "@hookform/resolvers/zod";
import { useRouter } from "next/navigation";
import { useForm } from "react-hook-form";
import { signInSchema, type SignInValues } from "@/lib/schemas";
import { useAuth } from "@/contexts/AuthContext";
import { useT } from "@/contexts/I18nContext";
import { useToast } from "@/lib/useToast";
import { AppVersion } from "@/components/AppVersion";
import { BrandMark, BrandWordmark } from "@/components/Brand";
import { LocaleSwitcher } from "@/components/LocaleSwitcher";
import { ThemeSwitcher } from "@/components/ThemeSwitcher";
import { Button } from "@/components/ui/button";
import { TextField } from "@/components/ui/form";

export default function LoginPage() {
  const { signIn } = useAuth();
  const { notifyError } = useToast();
  const t = useT();
  const router = useRouter();

  const form = useForm<SignInValues>({
    resolver: zodResolver(signInSchema),
    defaultValues: { username: "", password: "" },
  });

  const submit = form.handleSubmit(async ({ username, password }) => {
    try {
      await signIn(username, password);
      router.replace("/");
    } catch (reason) {
      if (reason instanceof ApiError && (reason.status === 401 || reason.status === 403)) {
        notifyError(new Error(t("auth.wrongCredentials")));
      } else {
        notifyError(reason, t("auth.failed"));
      }
      form.setValue("password", "");
    }
  });

  const submitting = form.formState.isSubmitting;

  return (
    <div className="relative grid h-dvh overflow-y-auto justify-items-center bg-background px-6 pt-16 pb-8 [align-items:safe_center]">
      <div className="absolute top-4 right-4 flex items-center gap-1">
        <LocaleSwitcher />
        <ThemeSwitcher />
      </div>

      <div className="w-full max-w-[21rem]">
        <form onSubmit={(event) => void submit(event)} className="flex flex-col gap-5" noValidate>
          <div className="mb-4 flex items-center justify-center gap-3 text-center">
            <BrandMark className="size-12" />
            <h1>
              <BrandWordmark className="text-4xl" />
            </h1>
          </div>

          <TextField
            label={t("field.username")}
            id="username"
            registration={form.register("username")}
            error={form.formState.errors.username && t("form.required")}
            autoComplete="username"
            autoCapitalize="none"
            spellCheck={false}
            disabled={submitting}
          />

          <TextField
            label={t("field.password")}
            id="password"
            type="password"
            registration={form.register("password")}
            error={form.formState.errors.password && t("form.required")}
            autoComplete="current-password"
            disabled={submitting}
          />

          <Button variant="primary" type="submit" className="mt-2" disabled={submitting}>
            {submitting ? t("auth.signingIn") : t("auth.signIn")}
          </Button>
        </form>
      </div>

      <AppVersion className="absolute inset-x-0 bottom-4" />
    </div>
  );
}
