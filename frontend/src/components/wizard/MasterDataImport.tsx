"use client";

import { useTranslations } from "next-intl";
import { useRef, useState, type ChangeEvent } from "react";
import { ErrorAlert } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode, type MasterDataImport as Result } from "@/lib/api/browser";
import { euroOf, german } from "@/lib/format";
import { readCsvFile } from "@/lib/csv";

const LINE_ERRORS = [
  "UNIT_NAME_REQUIRED",
  "INVALID_AREA",
  "INVALID_OCCUPANTS",
  "UNIT_CONFLICT",
  "TENANT_NAME_REQUIRED",
  "TENANT_NAME_INVALID",
  "INVALID_DATE",
  "TENANCY_ENDS_BEFORE_START",
  "INVALID_AMOUNT",
  "INVALID_EMAIL",
  "TENANCY_OVERLAP",
  "TOO_MANY_LINES",
];

/** PT-06: units and tenants from NELA's CSV template. The landlord sees what will be created first. */
export function MasterDataImport({ propertyId, onImported }: { propertyId: string; onImported: () => void }) {
  const t = useTranslations("Import");
  const [csv, setCsv] = useState<string | null>(null);
  const [preview, setPreview] = useState<Result | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const key = useRef(idempotencyKey());

  async function onFile(e: ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = "";
    if (!file) return;
    setError(null);
    const text = await readCsvFile(file);
    const { data, error: problem } = await browserApi.POST("/properties/{propertyId}/import/preview", {
      params: { path: { propertyId } },
      body: text,
      bodySerializer: (b: string) => b,
      headers: { "Content-Type": "text/csv" },
    });
    if (problem || !data) return setError(t("failed"));
    setCsv(text);
    setPreview(data);
    key.current = idempotencyKey();
  }

  async function importNow() {
    if (!csv) return;
    setBusy(true);
    const { error: problem } = await browserApi.POST("/properties/{propertyId}/import", {
      params: { path: { propertyId }, header: { "Idempotency-Key": key.current } },
      body: csv,
      bodySerializer: (b: string) => b,
      headers: { "Content-Type": "text/csv" },
    });
    setBusy(false);
    if (problem) return setError(t(problemCode(problem) === "IMPORT_INVALID" ? "invalid" : "failed"));
    setCsv(null);
    setPreview(null);
    onImported();
  }

  const ready = preview && preview.errors.length === 0 && (preview.units.length > 0 || preview.tenancies.length > 0);
  return (
    <section aria-labelledby="import-title" className="flex flex-col gap-3 rounded border border-slate-300 p-4">
      <h2 id="import-title" className="text-lg font-semibold">
        {t("title")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("help")}</p>
      <div className="flex flex-wrap items-center gap-4">
        <a
          className="text-brand-700 underline"
          href={`/api/v1/properties/${propertyId}/import/template`}
          download="wohnungen-und-mieter.csv"
        >
          {t("template")}
        </a>
        <label className="cursor-pointer rounded border border-slate-500 px-3 py-2 focus-within:outline focus-within:outline-2">
          {t("choose")}
          <input type="file" accept=".csv,text/csv" className="sr-only" onChange={onFile} />
        </label>
      </div>
      <ErrorAlert message={error} />
      {preview && (
        <div className="flex flex-col gap-3" data-testid="import-preview">
          {preview.errors.length > 0 && (
            <div className="rounded border border-amber-600 bg-amber-50 px-4 py-3" data-testid="import-line-errors">
              <p className="font-medium">{t("errorsTitle")}</p>
              <ul className="list-disc pl-5">
                {preview.errors.map((e) => (
                  <li key={`${e.line}-${e.code}`}>
                    {t(`error.${LINE_ERRORS.includes(e.code) ? e.code : "generic"}`, { line: e.line })}
                  </li>
                ))}
              </ul>
            </div>
          )}
          {preview.units.length > 0 && (
            <p>
              {t("units", { count: preview.units.filter((u) => !u.existing).length })}{" "}
              {preview.units.map((u) => u.name).join(", ")}
            </p>
          )}
          <ul className="space-y-1">
            {preview.tenancies.map((tn) => (
              <li key={tn.line}>
                {t("tenancy", {
                  unit: tn.unitName,
                  names: tn.tenantNames.join(", "),
                  from: german(tn.startDate),
                  prepayment: euroOf(tn.operatingCosts),
                })}
              </li>
            ))}
          </ul>
          {ready && (
            <div>
              <button
                type="button"
                disabled={busy}
                aria-busy={busy}
                className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
                onClick={() => void importNow()}
              >
                {t("importNow")}
              </button>
            </div>
          )}
        </div>
      )}
    </section>
  );
}
