"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent } from "react";
import { ErrorAlert, Field, SaveStatus, SelectField } from "@/components/forms";
import { KEY_METER_TYPES } from "@/components/wizard/CostsStep";
import { PeriodPicker } from "@/components/wizard/PeriodPicker";
import {
  browserApi,
  idempotencyKey,
  problemCode,
  type FuelUnit,
  type HeatingCostSplit,
  type HotWaterMethod,
  type MeterReadingSheetEntry,
  type MeterType,
  type RequiredReading,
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
import { readCsvFile } from "@/lib/csv";

const KEYS: KeyType[] = ["LIVING_AREA", "OCCUPANTS", "UNITS", "OWNERSHIP_SHARE", "CUSTOM", "CONSUMPTION"];

/** Wizard step "Verteilung, Heizung und CO2" (UC-04, CA-01, CA-04, CA-06). Everything saves itself (NF-03). */
export function DistributionStep() {
  return <PeriodPicker>{(period) => <Distribution period={period} />}</PeriodPicker>;
}

/** Writes to the period (heating, CO2) one after the other, each with the ETag the last one returned. */
type Settings = {
  co2Cost?: string;
  co2EmissionsKg?: string;
  surchargePercent: string;
  heatingCostSplit?: HeatingCostSplit;
};

function usePeriodWriter(period: Period) {
  const etagRef = useRef(`"${period.version}"`);
  const settingsRef = useRef<Settings>({
    co2Cost: period.co2Cost,
    co2EmissionsKg: period.co2EmissionsKg,
    surchargePercent: period.surchargePercent,
    heatingCostSplit: period.heatingCostSplit,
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
  const features = period.ruleSetFeatures ?? [];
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
                meters={features.includes("METERS")}
              />
            </li>
          ))}
        </ol>
      </section>
      {features.includes("METERS") && <MetersSection period={period} units={data.units} locked={locked} />}
      <HeatingForm
        period={period}
        writer={writer}
        initial={data.heating}
        units={data.units}
        consumers={data.consumers}
        locked={locked}
      />
      {features.includes("HEATING_COST_SPLIT") && <HeatingSplitForm period={period} writer={writer} locked={locked} />}
      <Co2Form period={period} writer={writer} locked={locked} />
    </div>
  );
}

type KeyDraft = { type: KeyType | ""; name: string; meterType: MeterType | ""; values: Record<string, string> };

function keyDraftOf(cost: Cost): KeyDraft {
  return {
    type: cost.key?.type ?? "",
    name: cost.key?.name ?? "",
    meterType: cost.key?.meterType ?? "",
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
  meters,
}: {
  cost: Cost;
  category: CostCategoryInfo | undefined;
  consumers: ConsumerInfo[];
  units: RentalUnit[];
  locked: boolean;
  meters: boolean;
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
    } else if (draft.type === "METER") {
      if (!draft.meterType) return null;
      key = { type: "METER", meterType: draft.meterType };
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
        {[...KEYS, ...(meters || draft.type === "METER" ? (["METER"] as KeyType[]) : [])].map((k) => (
          <option key={k} value={k}>
            {t(`keys.${k}`)}
          </option>
        ))}
      </SelectField>
      {draft.type === "" && <p className="text-sm text-red-800">{t("keyMissingHint")}</p>}
      {draft.type === "METER" && (
        <div className="space-y-2">
          <SelectField
            id={`${prefix}-meter`}
            label={tc("keyMeterType")}
            value={draft.meterType}
            onChange={(e) => setDraft((d) => ({ ...d, meterType: e.target.value as MeterType | "" }))}
          >
            <option value="">{tc("choose")}</option>
            {KEY_METER_TYPES.map((m) => (
              <option key={m} value={m}>
                {tc(`meterTypes.${m}`)}
              </option>
            ))}
          </SelectField>
          <p className="text-sm text-slate-700">{t("meterKeyHint")}</p>
        </div>
      )}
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
    const text = await readCsvFile(file);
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

const METER_TYPES: MeterType[] = [
  "COLD_WATER",
  "HOT_WATER",
  "HEAT",
  "HEAT_COST_ALLOCATOR",
  "HOT_WATER_HEAT",
  "ELECTRICITY",
  "GAS",
];

/**
 * PT-05: the property's meters and the readings this period needs: at its start, at every tenant
 * change in the meter's unit, and at its end. Each value saves itself.
 */
function MetersSection({ period, units, locked }: { period: Period; units: RentalUnit[]; locked: boolean }) {
  const t = useTranslations("Distribution");
  const tc = useTranslations("Costs");
  const [sheet, setSheet] = useState<MeterReadingSheetEntry[] | null>(null);
  const [unitId, setUnitId] = useState(units[0]?.id ?? "");
  const [type, setType] = useState<MeterType>("COLD_WATER");
  const [label, setLabel] = useState("");
  const [error, setError] = useState<string | null>(null);
  const key = useRef(idempotencyKey());

  const load = useCallback(async () => {
    const { data } = await browserApi.GET("/periods/{periodId}/meter-readings", {
      params: { path: { periodId: period.id } },
    });
    setSheet(data ?? []);
  }, [period.id]);
  useEffect(() => {
    let alive = true;
    (async () => {
      const { data } = await browserApi.GET("/periods/{periodId}/meter-readings", {
        params: { path: { periodId: period.id } },
      });
      if (alive) setSheet(data ?? []);
    })();
    return () => {
      alive = false;
    };
  }, [period.id]);

  async function add() {
    setError(null);
    if (!label.trim()) return setError(t("meterLabelRequired"));
    const { error: problem } = await browserApi.POST("/properties/{propertyId}/meters", {
      params: { path: { propertyId: period.propertyId }, header: { "Idempotency-Key": key.current } },
      body: { unitId: unitId || undefined, type, label: label.trim() },
    });
    key.current = idempotencyKey();
    if (problem) return setError(t("meterError"));
    setLabel("");
    await load();
  }

  async function remove(meterId: string) {
    await browserApi.DELETE("/meters/{meterId}", { params: { path: { meterId } } });
    await load();
  }

  if (!sheet) return null;
  return (
    <section id="zaehler" aria-labelledby="meters-title" className="flex scroll-mt-4 flex-col gap-4">
      <h2 id="meters-title" className="text-xl font-semibold">
        {t("metersTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("metersHelp")}</p>
      {sheet.length === 0 && <p>{t("noMeters")}</p>}
      <ul className="space-y-4">
        {sheet.map((entry) => (
          <li key={entry.meter.id} className="space-y-3 rounded border border-slate-300 p-4" data-testid="meter">
            <div className="flex flex-wrap items-baseline justify-between gap-2">
              <h3 className="font-semibold">
                {entry.meter.label} · {tc(`meterTypes.${entry.meter.type}`)} · {entry.unitName ?? t("building")}
              </h3>
              {!locked && (
                <button type="button" className="text-red-800 underline" onClick={() => void remove(entry.meter.id)}>
                  {t("meterDelete", { label: entry.meter.label })}
                </button>
              )}
            </div>
            <div className="grid gap-3 sm:grid-cols-3">
              {entry.required.map((r) => (
                <ReadingField
                  key={`${entry.meter.id}-${r.readOn}`}
                  meterId={entry.meter.id}
                  meterLabel={entry.meter.label}
                  required={r}
                  unit={tc(`meterUnits.${entry.meter.type}`)}
                  locked={locked}
                />
              ))}
            </div>
          </li>
        ))}
      </ul>
      {!locked && (
        <fieldset className="grid items-end gap-3 rounded border border-slate-200 p-4 sm:grid-cols-4">
          <legend className="px-1 font-medium">{t("meterAdd")}</legend>
          <SelectField
            id="meter-unit"
            label={t("meterUnit")}
            value={unitId}
            onChange={(e) => setUnitId(e.target.value)}
          >
            {units.map((u) => (
              <option key={u.id} value={u.id}>
                {u.name}
              </option>
            ))}
            <option value="">{t("building")}</option>
          </SelectField>
          <SelectField
            id="meter-type"
            label={t("meterType")}
            value={type}
            onChange={(e) => setType(e.target.value as MeterType)}
          >
            {METER_TYPES.map((m) => (
              <option key={m} value={m}>
                {tc(`meterTypes.${m}`)}
              </option>
            ))}
          </SelectField>
          <Field
            id="meter-label"
            label={t("meterLabel")}
            hint={t("meterLabelHint")}
            value={label}
            onChange={(e) => setLabel(e.target.value)}
          />
          <div>
            <button
              type="button"
              className="rounded border border-brand-700 px-4 py-2 font-semibold text-brand-700 hover:bg-brand-50"
              onClick={() => void add()}
            >
              {t("meterAddButton")}
            </button>
          </div>
          <div className="sm:col-span-4">
            <ErrorAlert message={error} />
          </div>
        </fieldset>
      )}
    </section>
  );
}

/** One required reading; saves itself with the reading's ETag ("0" for a new one). */
function ReadingField({
  meterId,
  meterLabel,
  required,
  unit,
  locked,
}: {
  meterId: string;
  meterLabel: string;
  required: RequiredReading;
  unit: string;
  locked: boolean;
}) {
  const t = useTranslations("Distribution");
  const day = required.reading?.readOn ?? required.readOn;
  const etag = useRef(`"${required.reading?.version ?? 0}"`);
  const [value, setValue] = useState(toGermanDecimal(required.reading?.value));
  const api = useMemo(() => (value.trim() === "" ? null : toApiDecimal(value, 4)), [value]);
  const save = useCallback(
    async (v: string | null): Promise<string | null> => {
      if (v === null) return "VALIDATION_FAILED";
      const { data, error } = await browserApi.PUT("/meters/{meterId}/readings/{readOn}", {
        params: { path: { meterId, readOn: day }, header: { "If-Match": etag.current } },
        body: { value: v },
      });
      if (error || !data) return problemCode(error);
      etag.current = `"${data.version}"`;
      return null;
    },
    [meterId, day],
  );
  const { state, flush } = useAutosave(api, api !== null && !locked, save);
  const id = `reading-${meterId}-${required.readOn}`;
  return (
    <div onBlur={flush}>
      <Field
        id={id}
        label={t(`readingPurpose.${required.purpose}`, { date: german(required.readOn), meter: meterLabel })}
        hint={unit}
        inputMode="decimal"
        value={value}
        disabled={locked}
        onChange={(e) => setValue(e.target.value)}
      />
      <SaveStatus state={state} id={`${id}-save`} />
    </div>
  );
}

type SplitDraft = {
  on: boolean;
  heatingPercent: string;
  hotWaterPercent: string;
  heatingMeterType: MeterType;
  hotWaterMethod: HotWaterMethod | "";
  temperature: string;
  fuelQuantity: string;
  fuelUnit: FuelUnit | "";
};

/**
 * CA-05: the landlord reads the meters and NELA splits heating and hot water by §§ 7–9 HeizkostenV
 * (instead of a metering service's results).
 */
function HeatingSplitForm({ period, writer, locked }: { period: Period; writer: Writer; locked: boolean }) {
  const t = useTranslations("Distribution");
  const s = period.heatingCostSplit;
  const [draft, setDraft] = useState<SplitDraft>({
    on: !!s,
    heatingPercent: toGermanDecimal(s?.heatingByConsumptionPercent ?? "70"),
    hotWaterPercent: toGermanDecimal(s?.hotWaterByConsumptionPercent ?? "70"),
    heatingMeterType: s?.heatingMeterType ?? "HEAT",
    hotWaterMethod: s?.hotWaterMethod ?? "",
    temperature: toGermanDecimal(s?.hotWaterTemperature ?? "60"),
    fuelQuantity: toGermanDecimal(s?.fuelQuantity),
    fuelUnit: s?.fuelUnit ?? "",
  });
  const set = <K extends keyof SplitDraft>(k: K, v: SplitDraft[K]) => setDraft((d) => ({ ...d, [k]: v }));

  const body = useMemo((): { split: HeatingCostSplit | undefined } | null => {
    if (!draft.on) return { split: undefined };
    const heating = toApiDecimal(draft.heatingPercent);
    const hotWater = toApiDecimal(draft.hotWaterPercent);
    if (heating === null || hotWater === null) return null;
    const temperature = draft.hotWaterMethod === "VOLUME" ? toApiDecimal(draft.temperature) : undefined;
    const fuel = draft.fuelQuantity.trim() === "" ? undefined : toApiDecimal(draft.fuelQuantity);
    if (temperature === null || fuel === null) return null;
    return {
      split: {
        heatingByConsumptionPercent: heating,
        hotWaterByConsumptionPercent: hotWater,
        heatingMeterType: draft.heatingMeterType,
        hotWaterMethod: draft.hotWaterMethod || undefined,
        hotWaterTemperature: temperature,
        fuelQuantity: fuel,
        fuelUnit: draft.fuelUnit || undefined,
      },
    };
  }, [draft]);

  const save = useCallback(
    (value: { split: HeatingCostSplit | undefined } | null) =>
      writer.serial(async (): Promise<string | null> => {
        if (!value) return "VALIDATION_FAILED";
        const settings = { ...writer.settings(), heatingCostSplit: value.split };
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
    <section id="heizkostenverordnung" aria-labelledby="split-title" className="flex scroll-mt-4 flex-col gap-4">
      <h2 id="split-title" className="text-xl font-semibold">
        {t("splitTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("splitHelp")}</p>
      <fieldset className="space-y-4" onBlur={flush} disabled={locked}>
        <legend className="sr-only">{t("splitTitle")}</legend>
        <label htmlFor="split-on" className="flex items-center gap-2">
          <input
            id="split-on"
            type="checkbox"
            className="h-5 w-5"
            checked={draft.on}
            onChange={(e) => set("on", e.target.checked)}
          />
          {t("splitOn")}
        </label>
        {draft.on && (
          <div className="grid gap-4 sm:grid-cols-2">
            <Field
              id="split-heating"
              label={t("splitHeatingPercent")}
              hint={t("splitPercentHint")}
              inputMode="decimal"
              value={draft.heatingPercent}
              onChange={(e) => set("heatingPercent", e.target.value)}
            />
            <Field
              id="split-hotwater"
              label={t("splitHotWaterPercent")}
              hint={t("splitPercentHint")}
              inputMode="decimal"
              value={draft.hotWaterPercent}
              onChange={(e) => set("hotWaterPercent", e.target.value)}
            />
            <SelectField
              id="split-meter"
              label={t("splitHeatingMeter")}
              value={draft.heatingMeterType}
              onChange={(e) => set("heatingMeterType", e.target.value as MeterType)}
            >
              <option value="HEAT">{t("splitMeters.HEAT")}</option>
              <option value="HEAT_COST_ALLOCATOR">{t("splitMeters.HEAT_COST_ALLOCATOR")}</option>
            </SelectField>
            <SelectField
              id="split-method"
              label={t("splitMethod")}
              hint={t("splitMethodHint")}
              value={draft.hotWaterMethod}
              onChange={(e) => set("hotWaterMethod", e.target.value as HotWaterMethod | "")}
            >
              <option value="">{t("splitMethods.NONE")}</option>
              <option value="MEASURED">{t("splitMethods.MEASURED")}</option>
              <option value="VOLUME">{t("splitMethods.VOLUME")}</option>
              <option value="AREA">{t("splitMethods.AREA")}</option>
            </SelectField>
            {draft.hotWaterMethod === "VOLUME" && (
              <Field
                id="split-temperature"
                label={t("splitTemperature")}
                inputMode="decimal"
                value={draft.temperature}
                onChange={(e) => set("temperature", e.target.value)}
              />
            )}
            {draft.hotWaterMethod !== "" && (
              <>
                <Field
                  id="split-fuel"
                  label={t("splitFuel")}
                  inputMode="decimal"
                  value={draft.fuelQuantity}
                  onChange={(e) => set("fuelQuantity", e.target.value)}
                />
                <SelectField
                  id="split-fuel-unit"
                  label={t("splitFuelUnit")}
                  value={draft.fuelUnit}
                  onChange={(e) => set("fuelUnit", e.target.value as FuelUnit | "")}
                >
                  <option value="">{t("splitChoose")}</option>
                  <option value="KWH_GROSS">{t("splitFuelUnits.KWH_GROSS")}</option>
                  <option value="KWH_NET">{t("splitFuelUnits.KWH_NET")}</option>
                  <option value="SOURCE_UNIT">{t("splitFuelUnits.SOURCE_UNIT")}</option>
                </SelectField>
              </>
            )}
          </div>
        )}
        <SaveStatus state={state} id="split-save" />
      </fieldset>
    </section>
  );
}
