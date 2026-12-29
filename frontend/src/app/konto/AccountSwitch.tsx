"use client";

import { useTranslations } from "next-intl";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { ErrorAlert } from "@/components/forms";
import { browserApi, type Session } from "@/lib/api/browser";

type Membership = NonNullable<Session["accounts"]>[number];

/** A user with several accounts (e.g. a tax advisor for several landlords) continues in another one. */
export function AccountSwitch({ accounts, currentId }: { accounts: Membership[]; currentId: string }) {
  const t = useTranslations("Account");
  const te = useTranslations("Errors");
  const router = useRouter();
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function enter(account: Membership) {
    setBusy(account.id);
    setError(null);
    const { error } = await browserApi.PUT("/me/current-account", { body: { accountId: account.id } });
    setBusy(null);
    if (error) return setError(te("generic"));
    router.push(account.role === "TAX_ADVISOR" ? "/unterlagen" : "/abrechnung");
    router.refresh();
  }

  return (
    <section aria-labelledby="accounts-title" className="space-y-3 rounded border border-slate-200 p-4">
      <h2 id="accounts-title" className="text-lg font-semibold">
        {t("accounts")}
      </h2>
      <p>{t("accountsIntro")}</p>
      <ErrorAlert message={error} />
      <ul className="divide-y divide-slate-200" data-testid="accounts">
        {accounts.map((a) => (
          <li key={a.id} className="flex flex-wrap items-center justify-between gap-2 py-2">
            <span>
              {a.name} – {t(`role${a.role}`)}
            </span>
            {a.id === currentId ? (
              <span className="text-slate-700">{t("currentAccount")}</span>
            ) : (
              <button
                type="button"
                onClick={() => enter(a)}
                disabled={busy !== null}
                aria-label={t("switchTo", { name: a.name })}
                className="underline disabled:opacity-60"
              >
                {t("switch")}
              </button>
            )}
          </li>
        ))}
      </ul>
    </section>
  );
}
