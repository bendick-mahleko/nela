"use client";

import { useTranslations } from "next-intl";
import { useState } from "react";
import { AuthCard, ErrorAlert, Field, SubmitButton } from "@/components/forms";
import { browserApi } from "@/lib/api/browser";

export default function ForgotPasswordPage() {
  const t = useTranslations("Forgot");
  const te = useTranslations("Errors");
  const tl = useTranslations("Login");
  const [busy, setBusy] = useState(false);
  const [done, setDone] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit(form: FormData) {
    setBusy(true);
    const { error } = await browserApi.POST("/auth/password-reset", { body: { email: String(form.get("email")) } });
    setBusy(false);
    if (error) setError(te("generic"));
    else setDone(true);
  }

  return (
    <AuthCard title={t("title")}>
      {done ? (
        <p role="status">{t("done")}</p>
      ) : (
        <form action={submit} method="post" className="space-y-4">
          <p>{t("intro")}</p>
          <ErrorAlert message={error} />
          <Field id="email" type="email" label={tl("email")} autoComplete="email" required />
          <SubmitButton busy={busy}>{t("submit")}</SubmitButton>
        </form>
      )}
    </AuthCard>
  );
}
