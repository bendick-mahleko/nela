"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { ErrorAlert, Field, SubmitButton } from "@/components/forms";
import { browserApi, problemCode } from "@/lib/api/browser";

/** Password step, then (if the user turned 2FA on) a TOTP or recovery code (AC-03, NF-05). */
export function LoginForm({ next }: { next: string }) {
  const t = useTranslations("Login");
  const te = useTranslations("Errors");
  const router = useRouter();
  const [step, setStep] = useState<"password" | "second">("password");
  const [recovery, setRecovery] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function done() {
    router.push(next);
    router.refresh();
  }

  async function submitPassword(form: FormData) {
    setBusy(true);
    setError(null);
    const { data, error } = await browserApi.POST("/auth/login", {
      body: { email: String(form.get("email")), password: String(form.get("password")) },
    });
    setBusy(false);
    if (error || !data) return setError(te(knownError(problemCode(error))));
    if (data.state === "SECOND_FACTOR_REQUIRED") setStep("second");
    else await done();
  }

  async function submitCode(form: FormData) {
    setBusy(true);
    setError(null);
    const value = String(form.get("code")).trim();
    const { data, error } = await browserApi.POST("/auth/login/second-factor", {
      body: recovery ? { recoveryCode: value } : { code: value },
    });
    setBusy(false);
    if (error || !data) return setError(te(knownError(problemCode(error))));
    await done();
  }

  if (step === "second") {
    return (
      <form action={submitCode} method="post" className="space-y-4">
        <ErrorAlert message={error} />
        <Field
          id="code"
          label={recovery ? t("recovery") : t("code")}
          hint={recovery ? t("recoveryHint") : t("codeHint")}
          autoComplete="one-time-code"
          inputMode={recovery ? "text" : "numeric"}
          required
          autoFocus
        />
        <SubmitButton busy={busy}>{t("confirm")}</SubmitButton>
        <p>
          <button type="button" className="text-brand-700 underline" onClick={() => setRecovery(!recovery)}>
            {recovery ? t("useCode") : t("useRecovery")}
          </button>
        </p>
      </form>
    );
  }

  return (
    <form action={submitPassword} method="post" className="space-y-4">
      <ErrorAlert message={error} />
      <Field id="email" type="email" label={t("email")} autoComplete="email" required />
      <Field id="password" type="password" label={t("password")} autoComplete="current-password" required />
      <SubmitButton busy={busy}>{t("submit")}</SubmitButton>
      <p className="text-sm">
        <Link href="/anmelden/passwort-vergessen" className="text-brand-700 underline">
          {t("forgot")}
        </Link>
      </p>
      <p className="text-sm">
        {t("noAccount")}{" "}
        <Link href="/registrieren" className="text-brand-700 underline">
          {t("signup")}
        </Link>
      </p>
    </form>
  );
}

const KNOWN = ["INVALID_CREDENTIALS", "EMAIL_NOT_VERIFIED", "INVALID_CODE", "RATE_LIMITED", "LOGIN_REQUIRED"];

export function knownError(code: string): string {
  return KNOWN.includes(code) ? code : "generic";
}
