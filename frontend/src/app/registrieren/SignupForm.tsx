"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useState } from "react";
import { ErrorAlert, Field, SubmitButton } from "@/components/forms";
import { browserApi, problemCode } from "@/lib/api/browser";

const KNOWN = [
  "WEAK_PASSWORD",
  "PASSWORD_BREACHED",
  "TERMS_REQUIRED",
  "TERMS_OUTDATED",
  "ACCOUNT_NAME_REQUIRED",
  "INVITATION_OTHER_ACCOUNT",
  "INVITATION_INVALID",
  "RATE_LIMITED",
  "VALIDATION_FAILED",
];

/**
 * Sign-up (AC-03) with the accepted terms and data-processing agreement (NF-04). With an invitation
 * the email address is fixed and the account name comes from the inviting account.
 */
export function SignupForm({
  termsVersion,
  invitationToken,
  invitedEmail,
}: {
  termsVersion: string;
  invitationToken?: string;
  invitedEmail?: string;
}) {
  const t = useTranslations("Signup");
  const te = useTranslations("Errors");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);

  async function submit(form: FormData) {
    setBusy(true);
    setError(null);
    const { error } = await browserApi.POST("/auth/signup", {
      body: {
        email: invitedEmail ?? String(form.get("email")),
        password: String(form.get("password")),
        displayName: String(form.get("displayName")),
        accountName: invitationToken ? undefined : String(form.get("accountName")),
        termsAccepted: form.get("terms") === "on",
        termsVersion,
        invitationToken,
      },
    });
    setBusy(false);
    if (error) {
      const code = problemCode(error);
      return setError(te(KNOWN.includes(code) ? code : "generic"));
    }
    setDone(true);
  }

  if (done) {
    return (
      <div role="status" className="space-y-3">
        <p>{invitationToken ? t("doneInvited") : t("done")}</p>
        <p>
          <Link href="/anmelden" className="text-brand-700 underline">
            {t("login")}
          </Link>
        </p>
      </div>
    );
  }

  return (
    <form action={submit} method="post" className="space-y-4">
      <ErrorAlert message={error} />
      <Field id="displayName" label={t("displayName")} autoComplete="name" required maxLength={120} />
      {invitedEmail ? (
        <Field id="email" type="email" label={t("email")} value={invitedEmail} readOnly />
      ) : (
        <Field id="email" type="email" label={t("email")} hint={t("emailHint")} autoComplete="email" required />
      )}
      <Field
        id="password"
        type="password"
        label={t("password")}
        hint={t("passwordHint")}
        autoComplete="new-password"
        minLength={12}
        required
      />
      {!invitationToken && (
        <Field id="accountName" label={t("accountName")} hint={t("accountNameHint")} required maxLength={120} />
      )}
      <div className="flex items-start gap-2">
        <input id="terms" name="terms" type="checkbox" required className="mt-1 h-5 w-5" />
        <label htmlFor="terms">
          {t.rich("terms", {
            terms: () => (
              <Link href="/nutzungsbedingungen" className="text-brand-700 underline" target="_blank">
                {t("termsLink")}
              </Link>
            ),
            dpa: () => (
              <Link href="/auftragsverarbeitung" className="text-brand-700 underline" target="_blank">
                {t("dpaLink")}
              </Link>
            ),
          })}
        </label>
      </div>
      <SubmitButton busy={busy}>{t("submit")}</SubmitButton>
      <p className="text-sm">
        {t("haveAccount")}{" "}
        <Link href="/anmelden" className="text-brand-700 underline">
          {t("login")}
        </Link>
      </p>
    </form>
  );
}
