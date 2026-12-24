"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import { ErrorAlert, Field, SaveStatus, SelectField, SubmitButton } from "@/components/forms";
import {
  browserApi,
  idempotencyKey,
  problemCode,
  type Cost,
  type CostCategory,
  type CostCategoryInfo,
  type CostInput,
  type KeyType,
  type MeterType,
  type LabourType,
  type Period,
  type Receipt,
} from "@/lib/api/browser";
import { toApiDecimal, toGermanDecimal } from "@/lib/decimal";
import { cents, euro, german } from "@/lib/format";
import { RECEIPT_ACCEPT, uploadReceipt } from "@/lib/receipts";
import { useAutosave } from "@/lib/useAutosave";

/** Keys the landlord picks here; consumption values are entered in the distribution step (Stage 6). */
const KEYS: KeyType[] = ["LIVING_AREA", "OCCUPANTS", "UNITS", "OWNERSHIP_SHARE", "CUSTOM"];
/** Meters whose consumption can split an operating cost (PT-05); heating goes through the HeizkostenV split. */
export const KEY_METER_TYPES: MeterType[] = ["COLD_WATER", "HOT_WATER", "ELECTRICITY", "GAS"];

/** Wizard step "Kosten und Belege" (UC-03, CE-01 to CE-06). Every cost saves itself (NF-03). */
export function CostsStep() {
  const t = useTranslations("Costs");
  const [propertyId, setPropertyId] = useState<string | null | undefined>(undefined);
  const [periods, setPeriods] = useState<Period[]>([]);
  const [selected, setSelected] = useState<string>("");
  const [creating, setCreating] = useState(false);

  useEffect(() => {
    (async () => {
      const first = (await browserApi.GET("/properties")).data?.[0];
      if (!first) return setPropertyId(null);
      const { data } = await browserApi.GET("/properties/{propertyId}/periods", {
        params: { path: { propertyId: first.id } },
      });
      setPeriods(data ?? []);
      setSelected(data?.[0]?.id ?? "");
      setPropertyId(first.id);
    })();
  }, []);

  if (propertyId === undefined) return null;
  if (propertyId === null) return <p>{t("noProperty")}</p>;

  const period = periods.find((p) => p.id === selected);
  const onCreated = (created: Period) => {
    setPeriods([created, ...periods]);
    setSelected(created.id);
    setCreating(false);
  };

  return (
    <div className="flex flex-col gap-8">
      {periods.length === 0 || creating ? (
        <PeriodForm propertyId={propertyId} onCreated={onCreated} />
      ) : (
        <div className="flex flex-wrap items-end gap-4">
          {periods.length > 1 && (
            <div className="min-w-64">
              <SelectField
                id="period"
                label={t("period")}
                value={selected}
                onChange={(e) => setSelected(e.target.value)}
              >
                {periods.map((p) => (
                  <option key={p.id} value={p.id}>
                    {t("periodOption", { from: german(p.dateFrom), to: german(p.dateTo) })}
                  </option>
                ))}
              </SelectField>
            </div>
          )}
          <button type="button" className="text-brand-700 underline" onClick={() => setCreating(true)}>
            {t("newPeriod")}
          </button>
        </div>
      )}
      {period && !creating && <PeriodCosts key={period.id} period={period} />}
    </div>
  );
}

/** The statement period; its end date decides the rule set (design decision N4). */
function PeriodForm({ propertyId, onCreated }: { propertyId: string; onCreated: (p: Period) => void }) {
  const t = useTranslations("Costs");
  const now = new Date();
  const year = now.getMonth() >= 9 ? now.getFullYear() : now.getFullYear() - 1;
  const [from, setFrom] = useState(`${year}-01-01`);
  const [to, setTo] = useState(`${year}-12-31`);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const key = useRef(idempotencyKey());

  async function submit(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    const { data, error: problem } = await browserApi.POST("/properties/{propertyId}/periods", {
      params: { path: { propertyId }, header: { "Idempotency-Key": key.current } },
      body: { dateFrom: from, dateTo: to },
    });
    setBusy(false);
    if (data) return onCreated(data);
    key.current = idempotencyKey();
    setError(t(`periodError.${knownPeriodError(problemCode(problem))}`));
  }

  return (
    <form onSubmit={submit} className="space-y-4 rounded border border-slate-300 p-4" noValidate>
      <h2 className="text-xl font-semibold">{t("periodHeading")}</h2>
      <p className="max-w-prose text-slate-800">{t("periodHelp")}</p>
      <div className="grid gap-4 sm:grid-cols-2">
        <Field
          id="period-from"
          type="date"
          label={t("periodFrom")}
          value={from}
          onChange={(e) => setFrom(e.target.value)}
          required
        />
        <Field
          id="period-to"
          type="date"
          label={t("periodTo")}
          value={to}
          onChange={(e) => setTo(e.target.value)}
          required
        />
      </div>
      <ErrorAlert message={error} />
      <SubmitButton busy={busy}>{t("createPeriod")}</SubmitButton>
    </form>
  );
}

const PERIOD_ERRORS = ["NO_RULE_SET", "PERIOD_OVERLAP", "PERIOD_TOO_LONG", "PERIOD_ENDS_BEFORE_START"];
function knownPeriodError(code: string) {
  return PERIOD_ERRORS.includes(code) ? code : "generic";
}

type Row = { key: string; cost: Cost | null };

function PeriodCosts({ period }: { period: Period }) {
  const t = useTranslations("Costs");
  const [categories, setCategories] = useState<CostCategoryInfo[] | null>(null);
  const [rows, setRows] = useState<Row[] | null>(null);
  const [saved, setSaved] = useState<Record<string, Cost>>({});
  const locked = period.state !== "DRAFT";

  useEffect(() => {
    (async () => {
      const path = { params: { path: { periodId: period.id } } };
      const [cats, costs] = await Promise.all([
        browserApi.GET("/periods/{periodId}/cost-categories", path),
        browserApi.GET("/periods/{periodId}/costs", path),
      ]);
      setCategories(cats.data ?? []);
      const list = costs.data ?? [];
      setRows(list.map((cost) => ({ key: cost.id, cost })));
      setSaved(Object.fromEntries(list.map((cost) => [cost.id, cost])));
    })();
  }, [period.id]);

  const onSaved = useCallback((key: string, cost: Cost) => setSaved((s) => ({ ...s, [key]: cost })), []);

  if (!categories || !rows) return null;
  return (
    <div className="flex flex-col gap-6">
      <p className="text-slate-800" data-testid="period-info">
        {t("periodInfo", {
          from: german(period.dateFrom),
          to: german(period.dateTo),
          due: german(period.statementDue),
          rules: period.ruleSetVersion,
        })}
      </p>
      {locked && <p className="rounded border border-slate-400 bg-slate-50 px-4 py-3">{t("locked")}</p>}
      {Object.values(saved).some((c) => c.draft) && (
        <p className="rounded border border-amber-600 bg-amber-50 px-4 py-3" data-testid="drafts-open">
          {t("draftsOpen", { count: Object.values(saved).filter((c) => c.draft).length })}
        </p>
      )}
      <Totals costs={Object.values(saved).filter((c) => !c.draft)} categories={categories} />
      {rows.length === 0 && <p>{t("none")}</p>}
      <ol className="space-y-4">
        {rows.map((row, i) => (
          <li key={row.key}>
            <CostCard
              period={period}
              rowKey={row.key}
              number={i + 1}
              initial={row.cost}
              categories={categories}
              locked={locked}
              onSaved={onSaved}
              onDeleted={() => {
                setRows(rows.filter((r) => r.key !== row.key));
                setSaved((s) => Object.fromEntries(Object.entries(s).filter(([key]) => key !== row.key)));
              }}
            />
          </li>
        ))}
      </ol>
      {!locked && (
        <button
          type="button"
          onClick={() => setRows([...rows, { key: crypto.randomUUID(), cost: null }])}
          className="self-start rounded border border-brand-700 px-4 py-2 font-semibold text-brand-700 hover:bg-brand-50"
        >
          {t("add")}
        </button>
      )}
    </div>
  );
}

/** Totals per category, and how many costs still lack a receipt. */
function Totals({ costs, categories }: { costs: Cost[]; categories: CostCategoryInfo[] }) {
  const t = useTranslations("Costs");
  if (costs.length === 0) return null;
  const sums = new Map<CostCategory, { amount: bigint; passable: bigint }>();
  const passableCategory = new Set(categories.filter((c) => c.passable).map((c) => c.category));
  for (const c of costs) {
    const s = sums.get(c.category) ?? { amount: BigInt(0), passable: BigInt(0) };
    // Costs of a non-passable kind stay with the landlord whatever their passable part says (BR-04).
    const passable = passableCategory.has(c.category) ? cents(c.passableAmount) : BigInt(0);
    sums.set(c.category, { amount: s.amount + cents(c.amount), passable: s.passable + passable });
  }
  const label = (c: CostCategory) => categories.find((x) => x.category === c)?.label ?? c;
  const total = [...sums.values()].reduce(
    (a, s) => ({ amount: a.amount + s.amount, passable: a.passable + s.passable }),
    { amount: BigInt(0), passable: BigInt(0) },
  );
  const withoutReceipt = costs.filter((c) => !c.receiptId).length;
  const order = categories.map((c) => c.category).filter((c) => sums.has(c));
  return (
    <div className="space-y-2">
      <div className="overflow-x-auto">
        <table className="w-full min-w-72 text-left" data-testid="cost-totals">
          <caption className="mb-2 text-left text-lg font-semibold">{t("totals")}</caption>
          <thead>
            <tr className="border-b border-slate-400">
              <th scope="col" className="py-1 pr-2">
                {t("category")}
              </th>
              <th scope="col" className="py-1 pr-2 text-right">
                {t("amount")}
              </th>
              <th scope="col" className="py-1 text-right">
                {t("passableColumn")}
              </th>
            </tr>
          </thead>
          <tbody>
            {order.map((c) => (
              <tr key={c} className="border-b border-slate-200">
                <th scope="row" className="py-1 pr-2 font-normal">
                  {label(c)}
                </th>
                <td className="py-1 pr-2 text-right tabular-nums">{euro(sums.get(c)!.amount)}</td>
                <td className="py-1 text-right tabular-nums">{euro(sums.get(c)!.passable)}</td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            <tr className="font-semibold">
              <th scope="row" className="py-1 pr-2">
                {t("sum")}
              </th>
              <td className="py-1 pr-2 text-right tabular-nums">{euro(total.amount)}</td>
              <td className="py-1 text-right tabular-nums">{euro(total.passable)}</td>
            </tr>
          </tfoot>
        </table>
      </div>
      {withoutReceipt > 0 && (
        <p className="text-slate-800" data-testid="missing-receipts">
          {t("missingReceipts", { count: withoutReceipt })}
        </p>
      )}
    </div>
  );
}

type CostDraft = {
  category: CostCategory | "";
  description: string;
  supplier: string;
  costDate: string;
  amount: string;
  partial: boolean;
  passable: string;
  labour: boolean;
  labourAmount: string;
  labourType: LabourType | "";
  ownPeriod: boolean;
  billedFrom: string;
  billedTo: string;
  /** "" = not chosen yet: the cost is calculated but blocks finalising (BR-09). */
  keyType: KeyType | "";
  keyName: string;
  /** Meter type of the meter key (PT-05). */
  keyMeterType: MeterType | "";
  /** Consumption values from the distribution step, kept unchanged here. */
  keyValues: Record<string, string> | undefined;
  receiptId: string;
};

function draftOf(c: Cost | null): CostDraft {
  return {
    category: c?.category ?? "",
    description: c?.description ?? "",
    supplier: c?.supplier ?? "",
    costDate: c?.costDate ?? "",
    amount: toGermanDecimal(c?.amount),
    partial: !!c && c.passableAmount !== c.amount,
    passable: toGermanDecimal(c?.passableAmount),
    labour: !!c && cents(c.labourAmount) > BigInt(0),
    labourAmount: c && cents(c.labourAmount) > BigInt(0) ? toGermanDecimal(c.labourAmount) : "",
    labourType: c?.labourType ?? "",
    ownPeriod: !!c?.billedFrom,
    billedFrom: c?.billedFrom ?? "",
    billedTo: c?.billedTo ?? "",
    keyType: c ? (c.key?.type ?? "") : "LIVING_AREA",
    keyName: c?.key?.name ?? "",
    keyMeterType: c?.key?.meterType ?? "",
    keyValues: c?.key?.values,
    receiptId: c?.receiptId ?? "",
  };
}

function inputOf(d: CostDraft): CostInput | null {
  const amount = toApiDecimal(d.amount);
  if (!d.category || !d.description.trim() || amount === null) return null;
  const passable = d.partial ? toApiDecimal(d.passable) : amount;
  if (passable === null || cents(passable) > cents(amount)) return null;
  const labour = d.labour ? toApiDecimal(d.labourAmount) : "0.00";
  if (labour === null || cents(labour) > cents(passable) || (d.labour && !d.labourType)) return null;
  if (d.ownPeriod && (!d.billedFrom || !d.billedTo || d.billedTo < d.billedFrom)) return null;
  if (d.keyType === "CUSTOM" && !d.keyName.trim()) return null;
  if (d.keyType === "METER" && !d.keyMeterType) return null;
  return {
    category: d.category,
    description: d.description.trim(),
    supplier: d.supplier.trim() || undefined,
    costDate: d.costDate || undefined,
    amount,
    passableAmount: passable,
    labourAmount: labour,
    labourType: d.labour && d.labourType ? d.labourType : undefined,
    billedFrom: d.ownPeriod ? d.billedFrom : undefined,
    billedTo: d.ownPeriod ? d.billedTo : undefined,
    key:
      d.keyType === ""
        ? undefined
        : d.keyType === "CUSTOM"
          ? { type: "CUSTOM", name: d.keyName.trim() }
          : d.keyType === "CONSUMPTION"
            ? { type: "CONSUMPTION", values: d.keyValues ?? {} }
            : d.keyType === "METER"
              ? { type: "METER", meterType: d.keyMeterType as MeterType }
              : { type: d.keyType },
    receiptId: d.receiptId || undefined,
  };
}

function CostCard({
  period,
  rowKey,
  number,
  initial,
  categories,
  locked,
  onSaved,
  onDeleted,
}: {
  period: Period;
  rowKey: string;
  number: number;
  initial: Cost | null;
  categories: CostCategoryInfo[];
  locked: boolean;
  onSaved: (key: string, cost: Cost) => void;
  onDeleted: () => void;
}) {
  const t = useTranslations("Costs");
  const [draft, setDraft] = useState<CostDraft>(() => draftOf(initial));
  const [hints, setHints] = useState(initial?.hints ?? []);
  const [upload, setUpload] = useState<{ kind: "idle" | "busy" | "done" | "error"; text: string }>({
    kind: "idle",
    text: "",
  });
  const id = useRef(initial?.id ?? null);
  const etag = useRef<string | null>(initial ? `"${initial.version}"` : null);
  const [isDraft, setIsDraft] = useState(initial?.draft ?? false);
  const [confirmError, setConfirmError] = useState<string | null>(null);
  const meters = period.ruleSetFeatures?.includes("METERS") ?? false;
  const createKey = useRef(idempotencyKey());
  const prefix = `cost-${number}`;

  const input = inputOf(draft);
  const save = useCallback(
    async (d: CostDraft): Promise<string | null> => {
      const body = inputOf(d);
      if (!body) return "VALIDATION_FAILED";
      const result = id.current
        ? await browserApi.PATCH("/costs/{costId}", {
            params: { path: { costId: id.current }, header: { "If-Match": etag.current ?? "" } },
            body,
          })
        : await browserApi.POST("/periods/{periodId}/costs", {
            params: { path: { periodId: period.id }, header: { "Idempotency-Key": createKey.current } },
            body,
          });
      if (result.error || !result.data) return problemCode(result.error);
      id.current = result.data.id;
      etag.current = `"${result.data.version}"`;
      setHints(result.data.hints);
      onSaved(rowKey, result.data);
      return null;
    },
    [period.id, rowKey, onSaved],
  );
  const { state, flush } = useAutosave(draft, input !== null && !locked, save);

  const set = <K extends keyof CostDraft>(field: K, value: CostDraft[K]) => setDraft((d) => ({ ...d, [field]: value }));
  const text =
    (
      field:
        | "description"
        | "supplier"
        | "costDate"
        | "amount"
        | "passable"
        | "labourAmount"
        | "billedFrom"
        | "billedTo"
        | "keyName",
    ) =>
    (e: { target: { value: string } }) =>
      set(field, e.target.value);
  const selected = categories.find((c) => c.category === draft.category);

  async function onFile(file: File | undefined) {
    if (!file) return;
    setUpload({ kind: "busy", text: t("receipt.checking") });
    const outcome = await uploadReceipt(file);
    if ("error" in outcome)
      return setUpload({ kind: "error", text: t(`receipt.error.${knownUploadError(outcome.error)}`) });
    const receipt = outcome.receipt;
    if (receipt.state === "REJECTED") {
      return setUpload({ kind: "error", text: t(`receipt.rejected.${knownRejection(receipt.reason)}`) });
    }
    applyReceipt(receipt);
  }

  /** CE-02: values from an e-invoice fill the empty fields; the landlord checks them. */
  function applyReceipt(receipt: Receipt) {
    const p = receipt.prefill;
    setDraft((d) => {
      if (!p) return { ...d, receiptId: receipt.id };
      const billed = p.billedFrom && p.billedTo && (p.billedFrom !== period.dateFrom || p.billedTo !== period.dateTo);
      return {
        ...d,
        receiptId: receipt.id,
        category: d.category || p.suggestedCategory || "",
        supplier: d.supplier || p.supplier || "",
        description: d.description || [p.supplier, p.invoiceNumber].filter(Boolean).join(", "),
        costDate: d.costDate || p.issueDate || "",
        amount: d.amount || toGermanDecimal(p.amount),
        ownPeriod: d.ownPeriod || !!billed,
        billedFrom: d.billedFrom || (billed ? p.billedFrom! : ""),
        billedTo: d.billedTo || (billed ? p.billedTo! : ""),
      };
    });
    const duplicate = receipt.duplicateOf ? ` ${t("receipt.duplicate")}` : "";
    const text = !p ? t("receipt.stored") : p.format === "OCR" ? t("receipt.ocr") : t("receipt.prefilled");
    setUpload({ kind: "done", text: text + duplicate });
  }

  /** CE-07: take a cost suggested from last year into this period. */
  async function confirm() {
    setConfirmError(null);
    await flush();
    if (!id.current) return;
    const { data, error } = await browserApi.POST("/costs/{costId}/confirm", {
      params: { path: { costId: id.current }, header: { "If-Match": etag.current ?? "" } },
    });
    if (error || !data) return setConfirmError(t("draftConfirmError"));
    etag.current = `"${data.version}"`;
    setIsDraft(false);
    onSaved(rowKey, data);
  }

  async function remove() {
    if (id.current) {
      const { error } = await browserApi.DELETE("/costs/{costId}", { params: { path: { costId: id.current } } });
      if (error) return;
    }
    onDeleted();
  }

  const passableCats = categories.filter((c) => c.passable);
  const otherCats = categories.filter((c) => !c.passable);

  return (
    <fieldset
      id={initial ? `cost-${initial.id}` : undefined}
      className="scroll-mt-4 space-y-4 rounded border border-slate-300 p-4"
      onBlur={flush}
      disabled={locked}
    >
      <legend className="px-1 font-semibold">
        {t("costLabel", { number })}
        {initial?.source === "ERIKA" && (
          <span className="ml-2 rounded bg-brand-50 px-2 py-0.5 text-sm font-normal text-brand-900">
            {t("fromErika")}
          </span>
        )}
        {isDraft && (
          <span className="ml-2 rounded bg-amber-100 px-2 py-0.5 text-sm font-normal text-amber-950">
            {t("draftBadge")}
          </span>
        )}
      </legend>
      {isDraft && (
        <div className="space-y-2 rounded border border-amber-600 bg-amber-50 px-4 py-3" data-testid="cost-draft">
          <p>{t("draftHelp")}</p>
          {!locked && (
            <button
              type="button"
              className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900"
              onClick={() => void confirm()}
            >
              {t("draftConfirm")}
            </button>
          )}
          <ErrorAlert message={confirmError} />
        </div>
      )}

      <SelectField
        id={`${prefix}-category`}
        label={t("category")}
        hint={selected?.explanation ?? t("categoryHint")}
        value={draft.category}
        onChange={(e) => {
          const category = e.target.value as CostCategory;
          const suggested = initial ? undefined : period.keyDefaults?.[category];
          setDraft((d) => ({
            ...d,
            category,
            ...(suggested && suggested.type !== "CONSUMPTION"
              ? { keyType: suggested.type, keyName: suggested.name ?? "", keyMeterType: suggested.meterType ?? "" }
              : {}),
          }));
        }}
        required
      >
        <option value="">{t("choose")}</option>
        <optgroup label={t("passableGroup")}>
          {passableCats.map((c) => (
            <option key={c.category} value={c.category}>
              {c.betrKvNumber ? `${c.betrKvNumber}. ${c.label}` : c.label}
            </option>
          ))}
        </optgroup>
        <optgroup label={t("otherGroup")}>
          {otherCats.map((c) => (
            <option key={c.category} value={c.category}>
              {c.label}
            </option>
          ))}
        </optgroup>
      </SelectField>

      {hints.length > 0 && (
        <ul
          className="space-y-1 rounded border border-amber-700 bg-amber-50 px-4 py-3 text-amber-950"
          data-testid="cost-hints"
        >
          {hints.map((h) => (
            <li key={h.code}>{h.message}</li>
          ))}
        </ul>
      )}

      <div className="grid gap-4 sm:grid-cols-2">
        <Field
          id={`${prefix}-description`}
          label={t("description")}
          value={draft.description}
          onChange={text("description")}
          required
        />
        <Field id={`${prefix}-supplier`} label={t("supplier")} value={draft.supplier} onChange={text("supplier")} />
        <Field
          id={`${prefix}-amount`}
          label={t("amountLabel")}
          hint={t("amountHint")}
          value={draft.amount}
          onChange={text("amount")}
          inputMode="decimal"
          required
        />
        <Field
          id={`${prefix}-date`}
          type="date"
          label={t("costDate")}
          value={draft.costDate}
          onChange={text("costDate")}
        />
      </div>

      <Toggle
        id={`${prefix}-partial`}
        label={t("partial")}
        checked={draft.partial}
        onChange={(v) => set("partial", v)}
      />
      {draft.partial && (
        <Field
          id={`${prefix}-passable`}
          label={t("passable")}
          hint={t("passableHint")}
          value={draft.passable}
          onChange={text("passable")}
          inputMode="decimal"
        />
      )}

      <Toggle id={`${prefix}-labour`} label={t("labour")} checked={draft.labour} onChange={(v) => set("labour", v)} />
      {draft.labour && (
        <div className="grid gap-4 sm:grid-cols-2">
          <Field
            id={`${prefix}-labour-amount`}
            label={t("labourAmount")}
            hint={t("labourHint")}
            value={draft.labourAmount}
            onChange={text("labourAmount")}
            inputMode="decimal"
          />
          <SelectField
            id={`${prefix}-labour-type`}
            label={t("labourType")}
            value={draft.labourType}
            onChange={(e) => set("labourType", e.target.value as LabourType | "")}
          >
            <option value="">{t("choose")}</option>
            <option value="HOUSEHOLD_SERVICES">{t("labourTypes.HOUSEHOLD_SERVICES")}</option>
            <option value="TRADES">{t("labourTypes.TRADES")}</option>
          </SelectField>
        </div>
      )}

      <Toggle
        id={`${prefix}-own-period`}
        label={t("ownPeriod")}
        checked={draft.ownPeriod}
        onChange={(v) => set("ownPeriod", v)}
      />
      {draft.ownPeriod && (
        <div className="grid gap-4 sm:grid-cols-2">
          <Field
            id={`${prefix}-billed-from`}
            type="date"
            label={t("billedFrom")}
            value={draft.billedFrom}
            onChange={text("billedFrom")}
          />
          <Field
            id={`${prefix}-billed-to`}
            type="date"
            label={t("billedTo")}
            hint={t("billedHint")}
            value={draft.billedTo}
            onChange={text("billedTo")}
          />
        </div>
      )}

      <div className="grid gap-4 sm:grid-cols-2">
        <SelectField
          id={`${prefix}-key`}
          label={t("key")}
          hint={t("keyHint")}
          value={draft.keyType}
          onChange={(e) => set("keyType", e.target.value as KeyType | "")}
        >
          <option value="">{t("keyLater")}</option>
          {[
            ...KEYS,
            ...(meters || draft.keyType === "METER" ? (["METER"] as KeyType[]) : []),
            ...(draft.keyType === "CONSUMPTION" ? (["CONSUMPTION"] as KeyType[]) : []),
          ].map((k) => (
            <option key={k} value={k}>
              {t(`keys.${k}`)}
            </option>
          ))}
        </SelectField>
        {draft.keyType === "CUSTOM" && (
          <Field id={`${prefix}-key-name`} label={t("keyName")} value={draft.keyName} onChange={text("keyName")} />
        )}
        {draft.keyType === "METER" && (
          <SelectField
            id={`${prefix}-key-meter`}
            label={t("keyMeterType")}
            value={draft.keyMeterType}
            onChange={(e) => set("keyMeterType", e.target.value as MeterType | "")}
          >
            <option value="">{t("choose")}</option>
            {KEY_METER_TYPES.map((m) => (
              <option key={m} value={m}>
                {t(`meterTypes.${m}`)}
              </option>
            ))}
          </SelectField>
        )}
      </div>

      <div className="space-y-2">
        <p className="font-medium">{t("receipt.heading")}</p>
        {draft.receiptId ? (
          <a className="text-brand-700 underline" href={`/api/v1/receipts/${draft.receiptId}/file`}>
            {t("receipt.open")}
          </a>
        ) : (
          <p className="text-sm text-slate-700">{t("receipt.missing")}</p>
        )}
        {!locked && (
          <div className="flex flex-wrap gap-3">
            <FileButton id={`${prefix}-file`} label={t("receipt.upload")} accept={RECEIPT_ACCEPT} onFile={onFile} />
            <FileButton id={`${prefix}-photo`} label={t("receipt.photo")} accept="image/*" capture onFile={onFile} />
          </div>
        )}
        <p
          role="status"
          aria-live="polite"
          data-upload-state={upload.kind}
          className={upload.kind === "error" ? "text-sm text-red-800" : "text-sm text-slate-700"}
        >
          {upload.text}
        </p>
      </div>

      <div className="flex flex-wrap items-center justify-between gap-2">
        <SaveStatus state={state} />
        {!locked && (
          <button type="button" onClick={remove} className="text-red-800 underline">
            {t("delete")}
          </button>
        )}
      </div>
    </fieldset>
  );
}

function Toggle({
  id,
  label,
  checked,
  onChange,
}: {
  id: string;
  label: string;
  checked: boolean;
  onChange: (v: boolean) => void;
}) {
  return (
    <label htmlFor={id} className="flex items-center gap-2">
      <input
        id={id}
        type="checkbox"
        className="h-5 w-5"
        checked={checked}
        onChange={(e) => onChange(e.target.checked)}
      />
      {label}
    </label>
  );
}

/** A file input styled as a button; `capture` opens the phone camera directly. */
function FileButton({
  id,
  label,
  accept,
  capture,
  onFile,
}: {
  id: string;
  label: string;
  accept: string;
  capture?: boolean;
  onFile: (f: File | undefined) => void;
}) {
  return (
    <label
      htmlFor={id}
      className="cursor-pointer rounded border border-brand-700 px-4 py-2 font-semibold text-brand-700 focus-within:outline focus-within:outline-2 hover:bg-brand-50"
    >
      {label}
      <input
        id={id}
        type="file"
        accept={accept}
        capture={capture ? "environment" : undefined}
        className="sr-only"
        onChange={(e) => {
          void onFile(e.target.files?.[0]);
          e.target.value = "";
        }}
      />
    </label>
  );
}

const UPLOAD_ERRORS = ["UNSUPPORTED_TYPE", "EMPTY", "RECEIPT_TOO_LARGE", "UPLOAD_FAILED", "SCAN_TIMEOUT"];
function knownUploadError(code: string) {
  return UPLOAD_ERRORS.includes(code) ? code : "generic";
}

const REJECTIONS = ["INFECTED", "UNSUPPORTED_TYPE"];
function knownRejection(reason: string | undefined) {
  return reason && REJECTIONS.includes(reason) ? reason : "generic";
}
