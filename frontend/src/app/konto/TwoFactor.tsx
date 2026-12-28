"use client";

import { useTranslations } from "next-intl";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { ErrorAlert, Field, SubmitButton } from "@/components/forms";
import { browserApi, problemCode } from "@/lib/api/browser";

/** Optional TOTP (NF-05), recommended to every landlord. */
export function TwoFactor({ enabled }: { enabled: boolean }) {
  const t = useTranslations("Account");
  const te = useTranslations("Errors");
  const router = useRouter();
  const [enrolment, setEnrolment] = useState<{ secret: string; otpauthUri: string } | null>(null);
  const [codes, setCodes] = useState<string[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  function fail(e: unknown) {
    const code = problemCode(e);
    setError(te(["INVALID_CODE", "CURRENT_PASSWORD_WRONG", "RATE_LIMITED"].includes(code) ? code : "generic"));
  }

  async function start(form: FormData) {
    setError(null);
    setBusy(true);
    const { data, error } = await browserApi.POST("/me/totp", {
      body: { password: String(form.get("enablePassword")) },
    });
    setBusy(false);
    if (error || !data) return fail(error);
    setEnrolment(data);
  }

  async function confirm(form: FormData) {
    setBusy(true);
    const { data, error } = await browserApi.POST("/me/totp/confirm", {
      body: { code: String(form.get("totpCode")).trim() },
    });
    setBusy(false);
    if (error || !data) return fail(error);
    setCodes(data.codes);
    setEnrolment(null);
  }

  async function disable(form: FormData) {
    setBusy(true);
    const { error } = await browserApi.POST("/me/totp/disable", {
      body: { password: String(form.get("confirmPassword")) },
    });
    setBusy(false);
    if (error) return fail(error);
    router.refresh();
  }

  return (
    <section aria-labelledby="twofactor-title" className="space-y-3 rounded border border-slate-200 p-4">
      <h2 id="twofactor-title" className="text-lg font-semibold">
        {t("twoFactor")}
      </h2>
      <ErrorAlert message={error} />
      {codes ? (
        <div className="space-y-2">
          <p>{t("recoveryIntro")}</p>
          <ul className="grid grid-cols-2 gap-1 font-mono" data-testid="recovery-codes">
            {codes.map((c) => (
              <li key={c}>{c}</li>
            ))}
          </ul>
          <button type="button" className="text-brand-700 underline" onClick={() => router.refresh()}>
            OK
          </button>
        </div>
      ) : enrolment ? (
        <form action={confirm} method="post" className="space-y-3">
          <p>{t("secretIntro")}</p>
          <p className="break-all font-mono" data-testid="totp-secret">
            {enrolment.secret}
          </p>
          <p>
            <a href={enrolment.otpauthUri} className="text-brand-700 underline">
              {t("openInApp")}
            </a>
          </p>
          <Field id="totpCode" label={t("code")} inputMode="numeric" autoComplete="one-time-code" required />
          <SubmitButton busy={busy}>{t("confirm")}</SubmitButton>
        </form>
      ) : enabled ? (
        <form action={disable} method="post" className="space-y-3">
          <p>{t("twoFactorOn")}</p>
          <Field id="confirmPassword" type="password" label={t("password")} autoComplete="current-password" required />
          <SubmitButton busy={busy}>{t("disable")}</SubmitButton>
        </form>
      ) : (
        <form action={start} method="post" className="space-y-3">
          <p>{t("twoFactorOff")}</p>
          <Field id="enablePassword" type="password" label={t("password")} autoComplete="current-password" required />
          <SubmitButton busy={busy}>{t("enable")}</SubmitButton>
        </form>
      )}
    </section>
  );
}
