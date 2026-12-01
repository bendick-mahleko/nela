"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useState } from "react";
import { ErrorAlert, Field, SubmitButton } from "@/components/forms";
import { browserApi, problemCode } from "@/lib/api/browser";

export function ResetForm({ token }: { token: string }) {
  const t = useTranslations("Reset");
  const ts = useTranslations("Signup");
  const te = useTranslations("Errors");
  const tl = useTranslations("Verify");
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit(form: FormData) {
    setBusy(true);
    setError(null);
    const { error } = await browserApi.POST("/auth/password-reset/confirm", {
      body: { token, newPassword: String(form.get("password")) },
    });
    setBusy(false);
    if (error) {
      const code = problemCode(error);
      return setError(
        te(
          ["INVALID_TOKEN", "WEAK_PASSWORD", "PASSWORD_BREACHED", "VALIDATION_FAILED"].includes(code)
            ? code
            : "generic",
        ),
      );
    }
    setDone(true);
  }

  if (done) {
    return (
      <div role="status" className="space-y-3">
        <p>{t("done")}</p>
        <Link href="/anmelden" className="text-brand-700 underline">
          {tl("login")}
        </Link>
      </div>
    );
  }
  return (
    <form action={submit} method="post" className="space-y-4">
      <ErrorAlert message={error} />
      <Field
        id="password"
        type="password"
        label={t("password")}
        hint={ts("passwordHint")}
        autoComplete="new-password"
        minLength={12}
        required
      />
      <SubmitButton busy={busy}>{t("submit")}</SubmitButton>
    </form>
  );
}
