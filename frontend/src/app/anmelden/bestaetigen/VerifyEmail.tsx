"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import { ErrorAlert } from "@/components/forms";
import { browserApi } from "@/lib/api/browser";

/** Confirms the address with the token from the email link, once, when the page opens. */
export function VerifyEmail({ token }: { token: string }) {
  const t = useTranslations("Verify");
  const te = useTranslations("Errors");
  const [state, setState] = useState<"working" | "done" | "failed">(token ? "working" : "failed");
  const started = useRef(false);

  useEffect(() => {
    if (!token || started.current) return;
    started.current = true;
    browserApi.POST("/auth/verify-email", { body: { token } }).then(({ error }) => setState(error ? "failed" : "done"));
  }, [token]);

  if (state === "failed") return <ErrorAlert message={te("INVALID_TOKEN")} />;
  if (state === "working") return <p role="status">{t("working")}</p>;
  return (
    <div role="status" className="space-y-3">
      <p>{t("done")}</p>
      <Link href="/anmelden" className="text-brand-700 underline">
        {t("login")}
      </Link>
    </div>
  );
}
