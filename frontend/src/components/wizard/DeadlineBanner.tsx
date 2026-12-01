"use client";

import { useTranslations } from "next-intl";
import { useEffect, useState } from "react";
import { browserApi, type Period } from "@/lib/api/browser";
import { german } from "@/lib/format";

/**
 * AC-01: the 12-month deadline of the newest period, on every wizard step until the statement is
 * sent. Amber from three months before, red from two weeks before and once it has passed.
 */
export function DeadlineBanner() {
  const t = useTranslations("Wizard");
  const [period, setPeriod] = useState<Period | null>(null);

  useEffect(() => {
    let alive = true;
    (async () => {
      const property = (await browserApi.GET("/properties")).data?.[0];
      if (!property) return;
      const { data } = await browserApi.GET("/properties/{propertyId}/periods", {
        params: { path: { propertyId: property.id } },
      });
      if (alive) setPeriod(data?.[0] ?? null);
    })();
    return () => {
      alive = false;
    };
  }, []);

  if (!period || period.state === "SENT") return null;
  const today = new Date(new Date().toLocaleDateString("sv-SE", { timeZone: "Europe/Berlin" }));
  const days = Math.round((new Date(period.statementDue).getTime() - today.getTime()) / 86_400_000);
  const tone =
    days <= 14
      ? "border-red-700 bg-red-50 text-red-900"
      : days <= 92
        ? "border-amber-600 bg-amber-50 text-amber-950"
        : "border-slate-300 bg-slate-50 text-slate-900";
  return (
    <p className={`rounded border px-4 py-2 ${tone}`} role="status" data-testid="deadline-banner">
      {days < 0
        ? t("deadlinePassed", { due: german(period.statementDue) })
        : t("deadline", { days, due: german(period.statementDue) })}
    </p>
  );
}
