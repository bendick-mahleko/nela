"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useState, type FormEvent } from "react";
import { ErrorAlert, Field } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode, type Account, type AccountExport } from "@/lib/api/browser";

function dateTime(iso: string): string {
  return new Date(iso).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "short", timeZone: "Europe/Berlin" });
}

/** AC-03: export all data as a ZIP (built by the worker), owner only. */
export function DataExport() {
  const t = useTranslations("Account");
  const [exports, setExports] = useState<AccountExport[] | null>(null);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    const { data } = await browserApi.GET("/exports");
    setExports(data ?? []);
  }, []);

  useEffect(() => {
    let alive = true;
    browserApi.GET("/exports").then(({ data }) => {
      if (alive) setExports(data ?? []);
    });
    return () => {
      alive = false;
    };
  }, []);

  const pending = exports?.some((e) => e.state === "PENDING") ?? false;
  useEffect(() => {
    if (!pending) return;
    const timer = setInterval(() => void load(), 1500);
    return () => clearInterval(timer);
  }, [pending, load]);

  async function request() {
    setError(null);
    const { error: problem } = await browserApi.POST("/exports", {
      params: { header: { "Idempotency-Key": idempotencyKey() } },
    });
    if (problem) return setError(t("exportError"));
    await load();
  }

  return (
    <section aria-labelledby="export-title" className="flex flex-col gap-3">
      <h2 id="export-title" className="text-xl font-semibold">
        {t("exportTitle")}
      </h2>
      <p className="text-slate-800">{t("exportHelp")}</p>
      <div>
        <button
          type="button"
          disabled={pending}
          onClick={() => void request()}
          className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
        >
          {t("exportStart")}
        </button>
      </div>
      <ErrorAlert message={error} />
      {exports && exports.length > 0 && (
        <div role="status">
          <ul className="space-y-1" data-testid="exports">
            {exports.map((e) => (
              <li key={e.id}>
                {e.state === "READY" ? (
                  <a className="text-brand-700 underline" href={`/api/v1/exports/${e.id}/file`}>
                    {t("exportReady", { date: dateTime(e.requestedAt), until: dateTime(e.expiresAt!) })}
                  </a>
                ) : (
                  t(`exportState.${e.state}`, { date: dateTime(e.requestedAt) })
                )}
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}

/** AC-03: close the account; everything is deleted 30 days later unless the closure is withdrawn. */
export function Closure({ accountName }: { accountName: string }) {
  const t = useTranslations("Account");
  const [account, setAccount] = useState<Account | null>(null);
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let alive = true;
    browserApi.GET("/account").then(({ data }) => {
      if (alive && data) setAccount(data);
    });
    return () => {
      alive = false;
    };
  }, []);

  async function close(e: FormEvent) {
    e.preventDefault();
    setError(null);
    const { data, error: problem } = await browserApi.POST("/account/closure", { body: { confirmation } });
    if (problem || !data)
      return setError(
        problemCode(problem) === "CLOSURE_CONFIRMATION_MISMATCH" ? t("closureMismatch") : t("closureError"),
      );
    setAccount(data);
  }

  async function withdraw() {
    const { data } = await browserApi.DELETE("/account/closure");
    if (data) setAccount(data);
  }

  if (!account) return null;
  return (
    <section aria-labelledby="closure-title" className="flex flex-col gap-3">
      <h2 id="closure-title" className="text-xl font-semibold">
        {t("closureTitle")}
      </h2>
      {account.deletionDueAt ? (
        <>
          <p
            className="rounded border border-red-700 bg-red-50 px-4 py-3 text-red-900"
            role="status"
            data-testid="closure-pending"
          >
            {t("closurePending", { date: dateTime(account.deletionDueAt) })}
          </p>
          <div>
            <button type="button" onClick={() => void withdraw()} className="rounded border border-slate-500 px-4 py-2">
              {t("closureWithdraw")}
            </button>
          </div>
        </>
      ) : (
        <form onSubmit={close} className="flex flex-col gap-3">
          <p className="text-slate-800">{t("closureHelp")}</p>
          <Field
            id="closure-confirmation"
            label={t("closureConfirm", { name: accountName })}
            value={confirmation}
            onChange={(e) => setConfirmation(e.target.value)}
            autoComplete="off"
          />
          <ErrorAlert message={error} />
          <div>
            <button
              type="submit"
              disabled={!confirmation.trim()}
              className="rounded bg-red-800 px-4 py-2 font-semibold text-white disabled:opacity-60"
            >
              {t("closureSubmit")}
            </button>
          </div>
        </form>
      )}
    </section>
  );
}
