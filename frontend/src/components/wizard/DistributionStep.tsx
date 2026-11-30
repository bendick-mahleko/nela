"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent } from "react";
import { ErrorAlert, Field, SaveStatus, SelectField } from "@/components/forms";
import { PeriodPicker } from "@/components/wizard/PeriodPicker";
import {
  browserApi,
  problemCode,
  type ConsumerInfo,
  type Cost,
  type CostCategoryInfo,
  type CostInput,
  type HeatingResults,
  type KeyType,
  type Period,
  type RentalUnit,
} from "@/lib/api/browser";
import { toApiDecimal, toGermanDecimal } from "@/lib/decimal";
import { euroOf, german, number } from "@/lib/format";
import { useAutosave } from "@/lib/useAutosave";

const KEYS: KeyType[] = ["LIVING_AREA", "OCCUPANTS", "UNITS", "OWNERSHIP_SHARE", "CUSTOM", "CONSUMPTION"];

/** Wizard step "Verteilung, Heizung und CO2" (UC-04, CA-01, CA-04, CA-06). Everything saves itself (NF-03). */
export function DistributionStep() {
  return <PeriodPicker>{(period) => <Distribution period={period} />}</PeriodPicker>;
}

/** Writes to the period (heating, CO2) one after the other, each with the ETag the last one returned. */
type Settings = { co2Cost?: string; co2EmissionsKg?: string; surchargePercent: string };

function usePeriodWriter(period: Period) {
  const etagRef = useRef(`"${period.version}"`);
  const settingsRef = useRef<Settings>({
    co2Cost: period.co2Cost,
    co2EmissionsKg: period.co2EmissionsKg,
    surchargePercent: period.surchargePercent,
  });
  const chain = useRef<Promise<unknown>>(Promise.resolve());
  return useMemo(
    () => ({
      etag: () => etagRef.current,
      setEtag: (value: string | null) => {
        if (value) etagRef.current = value;
      },
      settings: () => settingsRef.current,
      setSettings: (value: Settings) => {
        settingsRef.current = value;
      },
      serial: <T,>(task: () => Promise<T>): Promise<T> => {
        const run = chain.current.then(task, task);
        chain.current = run.catch(() => undefined);
        return run;
      },
    }),
    [],
  );
}

type Writer = ReturnType<typeof usePeriodWriter>;

function Distribution({ period }: { period: Period }) {
  const t = useTranslations("Distribution");
  const writer = usePeriodWriter(period);
  const [data, setData] = useState<{
    costs: Cost[];
    categories: CostCategoryInfo[];
    consumers: ConsumerInfo[];
    units: RentalUnit[];
    heating: HeatingResults;
  } | null>(null);

  useEffect(() => {
    (async () => {
      const path = { params: { path: { periodId: period.id } } };
      const [costs, categories, consumers, units, heating] = await Promise.all([
        browserApi.GET("/periods/{periodId}/costs", path),
        browserApi.GET("/periods/{periodId}/cost-categories", path),
        browserApi.GET("/periods/{periodId}/consumers", path),
        browserApi.GET("/properties/{propertyId}/units", { params: { path: { propertyId: period.propertyId } } }),
        browserApi.GET("/periods/{periodId}/heating", path),
      ]);
      writer.setEtag(heating.response.headers.get("ETag"));
      setData({
        costs: costs.data ?? [],
        categories: categories.data ?? [],
        consumers: consumers.data ?? [],
        units: units.data ?? [],
        heating: heating.data ?? { results: [] },
      });
    })();
  }, [period.id, period.propertyId, writer]);

  if (!data) return null;
  const locked = period.state !== "DRAFT";
  return (
    <div className="flex flex-col gap-10">
      {locked && <p className="rounded border border-slate-400 bg-slate-50 px-4 py-3">{t("locked")}</p>}
      <section aria-labelledby="keys-title" className="flex flex-col gap-4">
        <h2 id="keys-title" className="text-xl font-semibold">
          {t("keysTitle")}
        </h2>
        <p className="max-w-prose text-slate-800">{t("keysHelp")}</p>
        {data.costs.length === 0 && <p>{t("noCosts")}</p>}
        <ol className="space-y-4">
          {data.costs.map((cost) => (
            <li key={cost.id}>
              <KeyCard
                cost={cost}
                category={data.categories.find((c) => c.category === cost.category)}
                consumers={data.consumers}
                units={data.units}
                locked={locked}
              />
            </li>
          ))}
        </ol>
      </section>
      <HeatingForm
        period={period}
        writer={writer}
        initial={data.heating}
        units={data.units}
        consumers={data.consumers}
        locked={locked}
      />
      <Co2Form period={period} writer={writer} locked={locked} />
    </div>
  );
}

type KeyDraft = { type: KeyType | ""; name: string; values: Record<string, string> };

function keyDraftOf(cost: Cost): KeyDraft {
  return {
    type: cost.key?.type ?? "",
    name: cost.key?.name ?? "",
    values: Object.fromEntries(Object.entries(cost.key?.values ?? {}).map(([k, v]) => [k, toGermanDecimal(v)])),
  };
}

/** The key review (UC-04): every cost shows its key; consumption takes a value per tenancy and vacancy. */
function KeyCard({
  cost,
  category,
  consumers,
  units,
  locked,
}: {
  cost: Cost;
  category: CostCategoryInfo | undefined;
  consumers: ConsumerInfo[];
  units: RentalUnit[];
  locked: boolean;
}) {
  const t = useTranslations("Distribution");
  const tc = useTranslations("Costs");
  const [draft, setDraft] = useState<KeyDraft>(() => keyDraftOf(cost));
  const etag = useRef(`"${cost.version}"`);
  const prefix = `key-${cost.id}`;

  const body = useMemo((): CostInput | null => {
    let key: CostInput["key"];
    if (draft.type === "CUSTOM") {
      if (!draft.name.trim()) return null;
      key = { type: "CUSTOM", name: draft.name.trim() };
    } else if (draft.type === "CONSUMPTION") {
      const values: Record<string, string> = {};
      for (const c of consumers) {
        const text = draft.values[c.consumer] ?? "";
        if (text.trim() === "") return null;
        const value = toApiDecimal(text, 4);
        if (value === null) return null;
        values[c.consumer] = value;
      }
      if (Object.keys(values).length === 0) return null;
      key = { type: "CONSUMPTION", values };
    } else if (draft.type !== "") {
      key = { type: draft.type };
    }
    return {
      category: cost.category,
      description: cost.description,
      supplier: cost.supplier,
      costDate: cost.costDate,
      amount: cost.amount,
      passableAmount: cost.passableAmount,
      labourAmount: cost.labourAmount,
      labourType: cost.labourType,
      billedFrom: cost.billedFrom,
      billedTo: cost.billedTo,
      receiptId: cost.receiptId,
      key,
    };
  }, [draft, consumers, cost]);

  const save = useCallback(
    async (input: CostInput | null): Promise<string | null> => {
      if (!input) return "VALIDATION_FAILED";
      const { data, error } = await browserApi.PATCH("/costs/{costId}", {
        params: { path: { costId: cost.id }, header: { "If-Match": etag.current } },
        body: input,
      });
      if (error || !data) return problemCode(error);
      etag.current = `"${data.version}"`;
      return null;
    },
    [cost.id],
  );
  const { state, flush } = useAutosave(body, body !== null && !locked, save);

  const customNames = [...new Set(units.flatMap((u) => Object.keys(u.customKeys ?? {})))];

  return (
    <fieldset
      id={`key-${cost.id}`}
      className="scroll-mt-4 space-y-3 rounded border border-slate-300 p-4"
      onBlur={flush}
      disabled={locked}
    >
      <legend className="px-1 font-semibold">
        {cost.description} · {euroOf(cost.amount)}
      </legend>
      <p className="text-sm text-slate-700">{category?.label ?? cost.category}</p>
      <SelectField
        id={`${prefix}-type`}
        label={tc("key")}
        value={draft.type}
        onChange={(e) => setDraft((d) => ({ ...d, type: e.target.value as KeyType | "" }))}
      >
        <option value="">{t("keyMissing")}</option>
        {KEYS.map((k) => (
          <option key={k} value={k}>
            {t(`keys.${k}`)}
          </option>
        ))}
      </SelectField>
      {draft.type === "" && <p className="text-sm text-red-800">{t("keyMissingHint")}</p>}
      {draft.type === "CUSTOM" && (
        <div className="space-y-2">
          <SelectField
            id={`${prefix}-name`}
            label={tc("keyName")}
            value={draft.name}
            onChange={(e) => setDraft((d) => ({ ...d, name: e.target.value }))}
          >
            <option value="">{t("customChoose")}</option>
            {[...new Set([...customNames, ...(draft.name ? [draft.name] : [])])].map((n) => (
              <option key={n} value={n}>
                {n}
              </option>
            ))}
          </SelectField>
          {draft.name && (
            <ul className="text-sm text-slate-800">
              {units.map((u) => (
                <li key={u.id}>
                  {u.name}: {number(u.customKeys?.[draft.name] ?? "0")}
                </li>
              ))}
            </ul>
          )}
          <p className="text-sm text-slate-700">{t("customHint")}</p>
        </div>
      )}
      {draft.type === "CONSUMPTION" && (
        <div className="grid gap-3 sm:grid-cols-2">
          {consumers.map((c) => (
            <Field
              key={c.consumer}
              id={`${prefix}-${c.consumer.replace(":", "-")}`}
              label={t("consumerLabel", {
                unit: c.unitName,
                who: c.tenantNames?.join(", ") ?? t("vacancy"),
                from: german(c.from),
                to: german(c.to),
              })}
              inputMode="decimal"
              value={draft.values[c.consumer] ?? ""}
              onChange={(e) => setDraft((d) => ({ ...d, values: { ...d.values, [c.consumer]: e.target.value } }))}
            />
          ))}
        </div>
      )}
      <SaveStatus state={state} />
    </fieldset>
  );
}

type HeatingRow = { key: string; unitId: string; tenancyId: string; heating: string; hotWater: string };

function rowsOf(results: HeatingResults["results"], units: RentalUnit[]): HeatingRow[] {
  if (results.length > 0) {
    return results.map((r) => ({
      key: crypto.randomUUID(),
      unitId: r.unitId,
      tenancyId: r.tenancyId ?? "",
      heating: toGermanDecimal(r.heating),
      hotWater: toGermanDecimal(r.hotWater),
    }));
  }
  return units.map((u) => ({ key: crypto.randomUUID(), unitId: u.id, tenancyId: "", heating: "", hotWater: "" }));
}

/** Heating and hot-water results of the metering service (CA-04): typed in or from the CSV template. */
function HeatingForm({
  period,
  writer,
  initial,
  units,
  consumers,
  locked,
}: {
  period: Period;
  writer: Writer;
  initial: HeatingResults;
  units: RentalUnit[];
  consumers: ConsumerInfo[];
  locked: boolean;
}) {
  const t = useTranslations("Distribution");
  const [provider, setProvider] = useState(initial.provider ?? "");
  const [rows, setRows] = useState<HeatingRow[]>(() => rowsOf(initial.results, units));
  const [importErrors, setImportErrors] = useState<{ line: number; code: string }[]>([]);
  const [importProblem, setImportProblem] = useState<string | null>(null);

  const body = useMemo((): HeatingResults | null => {
    const results: HeatingResults["results"] = [];
    for (const r of rows) {
      if (r.heating.trim() === "" && r.hotWater.trim() === "") continue;
      const heating = toApiDecimal(r.heating || "0");
      const hotWater = toApiDecimal(r.hotWater || "0");
      if (heating === null || hotWater === null) return null;
      results.push({ unitId: r.unitId, tenancyId: r.tenancyId || undefined, heating, hotWater });
    }
    return { provider: provider.trim() || undefined, results };
  }, [rows, provider]);

  const save = useCallback(
    (value: HeatingResults | null) =>
      writer.serial(async (): Promise<string | null> => {
        if (!value) return "VALIDATION_FAILED";
        const { data, error, response } = await browserApi.PUT("/periods/{periodId}/heating", {
          params: { path: { periodId: period.id }, header: { "If-Match": writer.etag() } },
          body: value,
        });
        if (error || !data) return problemCode(error);
        writer.setEtag(response.headers.get("ETag"));
        return null;
      }),
    [period.id, writer],
  );
  const { state, flush } = useAutosave(body, body !== null && !locked, save);

  async function onFile(e: ChangeEvent<HTMLInputElement>) {
    const file = e.target.files?.[0];
    e.target.value = "";
    if (!file) return;
    setImportProblem(null);
    const text = await file.text();
    const { data, error } = await browserApi.POST("/periods/{periodId}/heating/import", {
      params: { path: { periodId: period.id } },
      body: text,
      bodySerializer: (b: string) => b,
      headers: { "Content-Type": "text/csv" },
    });
    if (error || !data) return setImportProblem(t("importFailed"));
    setImportErrors(data.errors);
    if (data.provider) setProvider(data.provider);
    if (data.results.length > 0) setRows(rowsOf(data.results, units));
  }

  const tenantsOf = (unitId: string) => consumers.filter((c) => c.unitId === unitId && c.tenancyId);
  const set = (key: string, field: keyof HeatingRow, value: string) =>
    setRows((rs) => rs.map((r) => (r.key === key ? { ...r, [field]: value } : r)));

  return (
    <section id="heizung" aria-labelledby="heating-title" className="flex scroll-mt-4 flex-col gap-4">
      <h2 id="heating-title" className="text-xl font-semibold">
        {t("heatingTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("heatingHelp")}</p>
      <div className="flex flex-wrap items-center gap-4">
        <a
          className="text-brand-700 underline"
          href={`/api/v1/periods/${period.id}/heating/template`}
          download="heizkosten-vorlage.csv"
        >
          {t("template")}
        </a>
        {!locked && (
          <label className="cursor-pointer rounded border border-slate-500 px-3 py-2 focus-within:outline focus-within:outline-2">
            {t("import")}
            <input type="file" accept=".csv,text/csv" className="sr-only" onChange={onFile} />
          </label>
        )}
      </div>
      <ErrorAlert message={importProblem} />
      {importErrors.length > 0 && (
        <div className="rounded border border-amber-600 bg-amber-50 px-4 py-3" data-testid="import-errors">
          <p className="font-medium">{t("importErrors")}</p>
          <ul className="list-disc pl-5">
            {importErrors.map((e) => (
              <li key={`${e.line}-${e.code}`}>{t(`importError.${knownImportError(e.code)}`, { line: e.line })}</li>
            ))}
          </ul>
        </div>
      )}
      <fieldset className="space-y-4" onBlur={flush} disabled={locked}>
        <legend className="sr-only">{t("heatingTitle")}</legend>
        <div className="max-w-sm">
          <Field
            id="heating-provider"
            label={t("provider")}
            value={provider}
            onChange={(e) => setProvider(e.target.value)}
          />
        </div>
        <ul className="space-y-3">
          {rows.map((r, i) => {
            const unit = units.find((u) => u.id === r.unitId);
            const tenants = tenantsOf(r.unitId);
            return (
              <li
                key={r.key}
                className="grid gap-3 rounded border border-slate-200 p-3 sm:grid-cols-4"
                data-testid="heating-row"
              >
                <p className="font-medium sm:col-span-4">{unit?.name}</p>
                {tenants.length > 1 || r.tenancyId ? (
                  <SelectField
                    id={`heating-${i}-tenancy`}
                    label={t("reading")}
                    value={r.tenancyId}
                    onChange={(e) => set(r.key, "tenancyId", e.target.value)}
                  >
                    <option value="">{t("wholeUnit")}</option>
                    {tenants.map((c) => (
                      <option key={c.consumer} value={c.tenancyId}>
                        {c.tenantNames?.join(", ")}
                      </option>
                    ))}
                  </SelectField>
                ) : (
                  <span className="hidden sm:block" />
                )}
                <Field
                  id={`heating-${i}-heating`}
                  label={t("heating")}
                  inputMode="decimal"
                  value={r.heating}
                  onChange={(e) => set(r.key, "heating", e.target.value)}
                />
                <Field
                  id={`heating-${i}-hotwater`}
                  label={t("hotWater")}
                  inputMode="decimal"
                  value={r.hotWater}
                  onChange={(e) => set(r.key, "hotWater", e.target.value)}
                />
                {!locked && (
                  <div className="flex items-end gap-3">
                    {tenants.length > 1 && (
                      <button
                        type="button"
                        className="text-brand-700 underline"
                        onClick={() =>
                          setRows((rs) => [
                            ...rs.slice(0, i + 1),
                            { key: crypto.randomUUID(), unitId: r.unitId, tenancyId: "", heating: "", hotWater: "" },
                            ...rs.slice(i + 1),
                          ])
                        }
                      >
                        {t("addReading")}
                      </button>
                    )}
                    {rows.filter((x) => x.unitId === r.unitId).length > 1 && (
                      <button
                        type="button"
                        className="text-red-800 underline"
                        onClick={() => setRows((rs) => rs.filter((x) => x.key !== r.key))}
                      >
                        {t("removeLine")}
                      </button>
                    )}
                  </div>
                )}
              </li>
            );
          })}
        </ul>
        <SaveStatus state={state} id="heating-save" />
      </fieldset>
    </section>
  );
}

const IMPORT_ERRORS = ["UNKNOWN_UNIT", "UNKNOWN_TENANT", "INVALID_AMOUNT", "MISSING_COLUMNS", "DUPLICATE_LINE"];
function knownImportError(code: string) {
  return IMPORT_ERRORS.includes(code) ? code : "generic";
}

/** CO2 costs and emissions from the fuel invoices, for the CO2 split (CA-06, CO2KostAufG). */
function Co2Form({ period, writer, locked }: { period: Period; writer: Writer; locked: boolean }) {
  const t = useTranslations("Distribution");
  const [cost, setCost] = useState(toGermanDecimal(period.co2Cost));
  const [kg, setKg] = useState(toGermanDecimal(period.co2EmissionsKg));

  const body = useMemo(() => {
    if (cost.trim() === "" && kg.trim() === "") return { co2Cost: undefined, co2EmissionsKg: undefined };
    const c = toApiDecimal(cost);
    const k = toApiDecimal(kg);
    return c !== null && k !== null ? { co2Cost: c, co2EmissionsKg: k } : null;
  }, [cost, kg]);

  const save = useCallback(
    (value: { co2Cost?: string; co2EmissionsKg?: string } | null) =>
      writer.serial(async (): Promise<string | null> => {
        if (!value) return "VALIDATION_FAILED";
        const settings = { ...writer.settings(), ...value };
        const { data, error, response } = await browserApi.PATCH("/periods/{periodId}", {
          params: { path: { periodId: period.id }, header: { "If-Match": writer.etag() } },
          body: settings,
        });
        if (error || !data) return problemCode(error);
        writer.setEtag(response.headers.get("ETag") ?? `"${data.version}"`);
        writer.setSettings(settings);
        return null;
      }),
    [period.id, writer],
  );
  const { state, flush } = useAutosave(body, body !== null && !locked, save);

  return (
    <section id="co2" aria-labelledby="co2-title" className="flex scroll-mt-4 flex-col gap-4">
      <h2 id="co2-title" className="text-xl font-semibold">
        {t("co2Title")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("co2Help")}</p>
      <fieldset className="grid gap-4 sm:grid-cols-2" onBlur={flush} disabled={locked}>
        <legend className="sr-only">{t("co2Title")}</legend>
        <Field
          id="co2-cost"
          label={t("co2Cost")}
          inputMode="decimal"
          value={cost}
          onChange={(e) => setCost(e.target.value)}
        />
        <Field id="co2-kg" label={t("co2Kg")} inputMode="decimal" value={kg} onChange={(e) => setKg(e.target.value)} />
        <div className="sm:col-span-2">
          <SaveStatus state={state} id="co2-save" />
        </div>
      </fieldset>
    </section>
  );
}
