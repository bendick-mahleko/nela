"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Field, SaveStatus } from "@/components/forms";
import { browserApi, problemCode, type ComparisonInput, type ComparisonRow } from "@/lib/api/browser";
import { toGermanDecimal, toSignedApiDecimal } from "@/lib/decimal";
import { euroOf } from "@/lib/format";
import { useAutosave } from "@/lib/useAutosave";

/**
 * Stage 11 parallel run: each beta landlord types in the figures of their original statement. A
 * difference to NELA's figures needs a written explanation; the operator's report lists what is open.
 */
export function Comparison({ periodId }: { periodId: string }) {
  const t = useTranslations("Beta");
  const [rows, setRows] = useState<ComparisonRow[] | null>(null);

  useEffect(() => {
    let alive = true;
    (async () => {
      const beta = await browserApi.GET("/beta");
      if (!alive || !beta.data?.enabled) return;
      const { data } = await browserApi.GET("/periods/{periodId}/comparison", { params: { path: { periodId } } });
      if (alive) setRows(data ?? []);
    })();
    return () => {
      alive = false;
    };
  }, [periodId]);

  const onSaved = useCallback(
    (row: ComparisonRow) => setRows((rs) => rs?.map((r) => (r.tenancyId === row.tenancyId ? row : r)) ?? null),
    [],
  );

  if (!rows || rows.length === 0) return null;
  const open = rows.filter((r) => r.status === "OPEN").length;
  return (
    <section
      aria-labelledby="comparison-title"
      className="flex flex-col gap-4 rounded border border-brand-700 p-4"
      data-testid="comparison"
    >
      <h2 id="comparison-title" className="text-xl font-semibold">
        {t("comparisonTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("comparisonHelp")}</p>
      <p role="status" data-testid="comparison-open">
        {open === 0 ? t("comparisonDone") : t("comparisonOpen", { count: open })}
      </p>
      {rows.map((row) => (
        <ComparisonCard key={row.tenancyId} periodId={periodId} initial={row} onSaved={onSaved} />
      ))}
    </section>
  );
}

type Draft = { total: string; balance: string; explanation: string };

function ComparisonCard({
  periodId,
  initial,
  onSaved,
}: {
  periodId: string;
  initial: ComparisonRow;
  onSaved: (row: ComparisonRow) => void;
}) {
  const t = useTranslations("Beta");
  const [draft, setDraft] = useState<Draft>({
    total: toGermanDecimal(initial.originalTotal),
    balance: toGermanDecimal(initial.originalBalance),
    explanation: initial.explanation ?? "",
  });
  const [row, setRow] = useState(initial);
  const etag = useRef(`"${initial.version}"`);
  const prefix = `comparison-${initial.tenancyId}`;

  const body = useMemo((): ComparisonInput | null => {
    const total = draft.total.trim() === "" ? undefined : toSignedApiDecimal(draft.total);
    const balance = draft.balance.trim() === "" ? undefined : toSignedApiDecimal(draft.balance);
    if (total === null || balance === null) return null;
    return { originalTotal: total, originalBalance: balance, explanation: draft.explanation.trim() || undefined };
  }, [draft]);

  const save = useCallback(
    async (input: ComparisonInput | null): Promise<string | null> => {
      if (!input) return "VALIDATION_FAILED";
      const { data, error, response } = await browserApi.PUT("/periods/{periodId}/comparison/{tenancyId}", {
        params: { path: { periodId, tenancyId: initial.tenancyId }, header: { "If-Match": etag.current } },
        body: input,
      });
      if (error || !data) return problemCode(error);
      etag.current = response.headers.get("ETag") ?? `"${data.version}"`;
      setRow(data);
      onSaved(data);
      return null;
    },
    [periodId, initial.tenancyId, onSaved],
  );
  const { state, flush } = useAutosave(body, body !== null, save);

  return (
    <fieldset className="space-y-3 rounded border border-slate-300 p-3" onBlur={flush} data-testid="comparison-row">
      <legend className="px-1 font-semibold">
        {row.unitName} · {row.tenantNames.join(", ")}
      </legend>
      <p className="text-sm">{t("nelaFigures", { total: euroOf(row.nelaTotal), balance: euroOf(row.nelaBalance) })}</p>
      <div className="grid gap-3 sm:grid-cols-2">
        <Field
          id={`${prefix}-total`}
          label={t("originalTotal")}
          inputMode="decimal"
          value={draft.total}
          onChange={(e) => setDraft((d) => ({ ...d, total: e.target.value }))}
        />
        <Field
          id={`${prefix}-balance`}
          label={t("originalBalance")}
          hint={t("originalBalanceHint")}
          inputMode="decimal"
          value={draft.balance}
          onChange={(e) => setDraft((d) => ({ ...d, balance: e.target.value }))}
        />
      </div>
      {row.totalDifference && row.status !== "MATCH" && (
        <p className="text-sm">
          {t("difference", { total: euroOf(row.totalDifference), balance: euroOf(row.balanceDifference ?? "0") })}
        </p>
      )}
      <div className="space-y-1">
        <label htmlFor={`${prefix}-explanation`} className="block font-medium">
          {t("explanation")}
        </label>
        <textarea
          id={`${prefix}-explanation`}
          rows={2}
          className="block w-full rounded border border-slate-500 px-3 py-2"
          value={draft.explanation}
          onChange={(e) => setDraft((d) => ({ ...d, explanation: e.target.value }))}
        />
      </div>
      <p data-testid="comparison-status" data-status={row.status} className="text-sm font-medium">
        {t(`status.${row.status}`)}
      </p>
      <SaveStatus state={state} />
    </fieldset>
  );
}
