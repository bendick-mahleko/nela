"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useEffect, useState } from "react";
import { browserApi } from "@/lib/api/browser";

/** The feedback link in the header, only while the beta runs (Stage 11). */
export function BetaLink({ className }: { className: string }) {
  const t = useTranslations("Beta");
  const [enabled, setEnabled] = useState(false);
  useEffect(() => {
    let alive = true;
    browserApi.GET("/beta").then(({ data }) => {
      if (alive) setEnabled(!!data?.enabled);
    });
    return () => {
      alive = false;
    };
  }, []);
  if (!enabled) return null;
  return (
    <Link href="/feedback" className={className}>
      {t("feedbackLink")}
    </Link>
  );
}

/** Redeem a beta code for a free licence (shown in the licence panel while the beta runs). */
export function BetaCodeForm({ onRedeemed }: { onRedeemed: () => void }) {
  const t = useTranslations("Beta");
  const [enabled, setEnabled] = useState(false);
  const [code, setCode] = useState("");
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    browserApi.GET("/beta").then(({ data }) => {
      if (alive) setEnabled(!!data?.enabled);
    });
    return () => {
      alive = false;
    };
  }, []);
  if (!enabled) return null;

  async function redeem(e: React.FormEvent) {
    e.preventDefault();
    setError(null);
    const { error: problem } = await browserApi.POST("/billing/beta-code", { body: { code } });
    if (problem) return setError(t("codeInvalid"));
    onRedeemed();
  }

  return (
    <form onSubmit={redeem} className="flex flex-wrap items-end gap-3">
      <div className="space-y-1">
        <label htmlFor="beta-code" className="block font-medium">
          {t("codeLabel")}
        </label>
        <input
          id="beta-code"
          value={code}
          onChange={(e) => setCode(e.target.value)}
          autoComplete="off"
          aria-describedby={error ? "beta-code-error" : undefined}
          className="block rounded border border-slate-500 px-3 py-2"
        />
      </div>
      <button
        type="submit"
        disabled={code.trim().length < 4}
        className="rounded border border-slate-500 px-4 py-2 disabled:opacity-60"
      >
        {t("codeRedeem")}
      </button>
      {error && (
        <p id="beta-code-error" role="alert" className="w-full text-sm text-red-800">
          {error}
        </p>
      )}
    </form>
  );
}
