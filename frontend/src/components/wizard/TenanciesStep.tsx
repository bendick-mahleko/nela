"use client";

import { MasterDataImport } from "@/components/wizard/MasterDataImport";
import { useTranslations } from "next-intl";
import { useCallback, useEffect, useRef, useState } from "react";
import { Field, SaveStatus, TextAreaField } from "@/components/forms";
import {
  browserApi,
  idempotencyKey,
  problemCode,
  type CostCategory,
  type RentalUnit,
  type Tenancy,
} from "@/lib/api/browser";
import { toApiDecimal, toGermanDecimal } from "@/lib/decimal";
import { useAutosave } from "@/lib/useAutosave";

/** The BetrKV items a lease can name (§ 2 Nr. 1–17); the default is all of them (PT-04). */
const LEASE_ITEMS: CostCategory[] = [
  "GRUNDSTEUER",
  "WASSERVERSORGUNG",
  "ENTWAESSERUNG",
  "HEIZUNG",
  "WARMWASSER",
  "HEIZUNG_UND_WARMWASSER",
  "AUFZUG",
  "STRASSENREINIGUNG_MUELL",
  "GEBAEUDEREINIGUNG_UNGEZIEFER",
  "GARTENPFLEGE",
  "BELEUCHTUNG",
  "SCHORNSTEINREINIGUNG",
  "VERSICHERUNG",
  "HAUSWART",
  "ANTENNE_BREITBAND",
  "WAESCHEPFLEGE",
  "SONSTIGE",
];

/** Wizard step "Mieter und Vorauszahlungen" (UC-02, PT-03, PT-04). Saved automatically (NF-03). */
export function TenanciesStep() {
  const t = useTranslations("Tenancies");
  const [units, setUnits] = useState<RentalUnit[] | null>(null);
  const [propertyId, setPropertyId] = useState<string | null>(null);
  const [loads, setLoads] = useState(0);

  useEffect(() => {
    (async () => {
      const properties = (await browserApi.GET("/properties")).data ?? [];
      const first = properties[0];
      if (!first) return setUnits([]);
      setPropertyId(first.id);
      const { data } = await browserApi.GET("/properties/{propertyId}/units", {
        params: { path: { propertyId: first.id } },
      });
      setUnits(data ?? []);
    })();
  }, [loads]);

  if (units === null) return null;
  const importer = propertyId && <MasterDataImport propertyId={propertyId} onImported={() => setLoads((n) => n + 1)} />;
  if (units.length === 0) {
    return (
      <div className="flex flex-col gap-6">
        <p>{t("noUnits")}</p>
        {importer}
      </div>
    );
  }
  return (
    <div key={loads} className="flex flex-col gap-10">
      {importer}
      {units.map((unit) => (
        <UnitTenancies key={unit.id} unit={unit} />
      ))}
    </div>
  );
}

type Row = { key: string; tenancy: Tenancy | null; start: string; end: string };

function UnitTenancies({ unit }: { unit: RentalUnit }) {
  const t = useTranslations("Tenancies");
  // null until loaded: rows added before the load finished would otherwise be overwritten.
  const [rows, setRows] = useState<Row[] | null>(null);

  useEffect(() => {
    browserApi.GET("/units/{unitId}/tenancies", { params: { path: { unitId: unit.id } } }).then(({ data }) =>
      setRows(
        (data ?? []).map((tenancy) => ({
          key: tenancy.id,
          tenancy,
          start: tenancy.startDate,
          end: tenancy.endDate ?? "",
        })),
      ),
    );
  }, [unit.id]);

  const onDates = useCallback((key: string, start: string, end: string) => {
    setRows((current) => (current ?? []).map((r) => (r.key === key ? { ...r, start, end } : r)));
  }, []);

  if (rows === null) return null;
  return (
    <section aria-labelledby={`unit-${unit.id}`} className="space-y-4">
      <h2 id={`unit-${unit.id}`} className="text-xl font-semibold">
        {t("unitHeading", { name: unit.name })}
      </h2>
      {rows.length === 0 && <p>{t("none")}</p>}
      <Vacancies rows={rows} />
      <ol className="space-y-4">
        {rows.map((row, i) => (
          <li key={row.key}>
            <TenancyCard
              unitId={unit.id}
              rowKey={row.key}
              number={i + 1}
              initial={row.tenancy}
              onDates={onDates}
              onDeleted={() => setRows(rows.filter((r) => r.key !== row.key))}
            />
          </li>
        ))}
      </ol>
      <button
        type="button"
        onClick={() => setRows([...rows, { key: crypto.randomUUID(), tenancy: null, start: "", end: "" }])}
        className="rounded border border-brand-700 px-4 py-2 font-semibold text-brand-700 hover:bg-brand-50"
      >
        {t("add")}
      </button>
    </section>
  );
}

/** Gaps between consecutive tenancies are vacancy, whose costs the landlord bears (CA-03). */
function Vacancies({ rows }: { rows: Row[] }) {
  const t = useTranslations("Tenancies");
  const dated = rows.filter((r) => r.start).sort((a, b) => a.start.localeCompare(b.start));
  const notes: string[] = [];
  dated.forEach((r, i) => {
    const next = dated[i + 1];
    if (!r.end) return;
    const free = addDays(r.end, 1);
    if (!next) notes.push(t("vacantFrom", { from: german(free) }));
    else if (next.start > free) notes.push(t("vacancy", { from: german(free), to: german(addDays(next.start, -1)) }));
  });
  if (notes.length === 0) return null;
  return (
    <ul className="space-y-1 text-slate-800" data-testid="vacancies">
      {notes.map((n) => (
        <li key={n}>{n}</li>
      ))}
    </ul>
  );
}

function addDays(iso: string, days: number): string {
  const d = new Date(`${iso}T00:00:00Z`);
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

function german(iso: string): string {
  const [y, m, d] = iso.split("-");
  return `${d}.${m}.${y}`;
}

type PrepaymentDraft = { validFrom: string; operatingCosts: string; heating: string };
type TenancyDraft = {
  names: string;
  address: string;
  email: string;
  start: string;
  end: string;
  occupants: string;
  prepayments: PrepaymentDraft[];
  agreed: CostCategory[];
};

function TenancyCard({
  unitId,
  rowKey,
  number,
  initial,
  onDates,
  onDeleted,
}: {
  unitId: string;
  rowKey: string;
  number: number;
  initial: Tenancy | null;
  onDates: (key: string, start: string, end: string) => void;
  onDeleted: () => void;
}) {
  const t = useTranslations("Tenancies");
  const tc = useTranslations("Categories");
  const [draft, setDraft] = useState<TenancyDraft>({
    names: initial?.tenantNames.join(", ") ?? "",
    address: initial?.correspondenceAddress ?? "",
    email: initial?.email ?? "",
    start: initial?.startDate ?? "",
    end: initial?.endDate ?? "",
    occupants: initial?.occupants != null ? String(initial.occupants) : "",
    prepayments: (initial?.prepayments ?? []).map((p) => ({
      validFrom: p.validFrom,
      operatingCosts: toGermanDecimal(p.operatingCosts),
      heating: toGermanDecimal(p.heating),
    })),
    agreed: initial?.agreedItems ? LEASE_ITEMS.filter((c) => initial.agreedItems?.includes(c)) : LEASE_ITEMS,
  });
  const id = useRef(initial?.id ?? null);
  const etag = useRef<string | null>(initial ? `"${initial.version}"` : null);
  const createKey = useRef(idempotencyKey());

  const names = draft.names
    .split(",")
    .map((n) => n.trim())
    .filter(Boolean);
  const prepaymentsValid = draft.prepayments.every(
    (p) => p.validFrom && toApiDecimal(p.operatingCosts) !== null && toApiDecimal(p.heating || "0") !== null,
  );
  const valid =
    names.length > 0 &&
    draft.start !== "" &&
    (draft.end === "" || draft.end >= draft.start) &&
    prepaymentsValid &&
    /^([0-9]{1,2})?$/.test(draft.occupants);

  const save = useCallback(
    async (d: TenancyDraft): Promise<string | null> => {
      const body = {
        tenantNames: d.names
          .split(",")
          .map((n) => n.trim())
          .filter(Boolean),
        correspondenceAddress: d.address || undefined,
        email: d.email || undefined,
        startDate: d.start,
        endDate: d.end || undefined,
        occupants: d.occupants ? Number(d.occupants) : undefined,
        prepayments: d.prepayments.map((p) => ({
          validFrom: p.validFrom,
          operatingCosts: toApiDecimal(p.operatingCosts) ?? "0",
          heating: toApiDecimal(p.heating || "0") ?? "0",
        })),
        // All items ticked = the default "all BetrKV items" (absent in the API).
        agreedItems: d.agreed.length === LEASE_ITEMS.length ? undefined : d.agreed,
      };
      const result = id.current
        ? await browserApi.PATCH("/tenancies/{tenancyId}", {
            params: { path: { tenancyId: id.current }, header: { "If-Match": etag.current ?? "" } },
            body,
          })
        : await browserApi.POST("/units/{unitId}/tenancies", {
            params: { path: { unitId }, header: { "Idempotency-Key": createKey.current } },
            body,
          });
      if (result.error || !result.data) return problemCode(result.error);
      id.current = result.data.id;
      etag.current = `"${result.data.version}"`;
      onDates(rowKey, d.start, d.end);
      return null;
    },
    [unitId, rowKey, onDates],
  );
  const { state, flush } = useAutosave(draft, valid, save);
  const prefix = `tenancy-${unitId.slice(0, 8)}-${number}`;
  const set =
    (field: "names" | "address" | "email" | "start" | "end" | "occupants") => (e: { target: { value: string } }) =>
      setDraft({ ...draft, [field]: e.target.value });
  const setPrepayment = (i: number, field: keyof PrepaymentDraft, value: string) =>
    setDraft({ ...draft, prepayments: draft.prepayments.map((p, j) => (j === i ? { ...p, [field]: value } : p)) });

  async function remove() {
    if (id.current) await browserApi.DELETE("/tenancies/{tenancyId}", { params: { path: { tenancyId: id.current } } });
    onDeleted();
  }

  const today = new Date().toLocaleDateString("sv-SE", { timeZone: "Europe/Berlin" });
  const ended = !!initial?.endDate && initial.endDate < today && draft.names !== "Ehemalige Mieter";
  const [anonymiseError, setAnonymiseError] = useState<string | null>(null);
  async function anonymise() {
    if (!id.current) return;
    const { data, error } = await browserApi.POST("/tenancies/{tenancyId}/anonymise", {
      params: { path: { tenancyId: id.current } },
    });
    if (error || !data) return setAnonymiseError(t("anonymiseError"));
    etag.current = `"${data.version}"`;
    setDraft((d) => ({ ...d, names: data.tenantNames.join(", "), address: "", email: "" }));
  }

  return (
    <fieldset className="space-y-4 rounded border border-slate-300 p-4" onBlur={flush}>
      <legend className="px-1 font-semibold">{t("tenancyLabel", { number })}</legend>
      <div className="grid gap-4 sm:grid-cols-2">
        <Field
          id={`${prefix}-names`}
          label={t("names")}
          hint={t("namesHint")}
          value={draft.names}
          onChange={set("names")}
          required
        />
        <TextAreaField
          id={`${prefix}-address`}
          label={t("address")}
          hint={t("addressHint")}
          value={draft.address}
          onChange={set("address")}
          maxLength={300}
          autoComplete="off"
        />
        <Field id={`${prefix}-email`} type="email" label={t("email")} value={draft.email} onChange={set("email")} />
        <Field
          id={`${prefix}-occupants`}
          label={t("occupants")}
          value={draft.occupants}
          onChange={set("occupants")}
          inputMode="numeric"
        />
        <Field
          id={`${prefix}-start`}
          type="date"
          label={t("start")}
          value={draft.start}
          onChange={set("start")}
          required
        />
        <Field
          id={`${prefix}-end`}
          type="date"
          label={t("end")}
          hint={t("endHint")}
          value={draft.end}
          onChange={set("end")}
        />
      </div>

      <fieldset className="space-y-2">
        <legend className="font-medium">{t("prepayments")}</legend>
        <p className="text-sm text-slate-700">{t("prepaymentsHint")}</p>
        {draft.prepayments.map((p, i) => (
          <div key={i} className="grid items-end gap-3 sm:grid-cols-4">
            <Field
              id={`${prefix}-pp${i}-from`}
              type="date"
              label={t("validFrom")}
              value={p.validFrom}
              onChange={(e) => setPrepayment(i, "validFrom", e.target.value)}
              required
            />
            <Field
              id={`${prefix}-pp${i}-op`}
              label={t("operating")}
              value={p.operatingCosts}
              onChange={(e) => setPrepayment(i, "operatingCosts", e.target.value)}
              inputMode="decimal"
              required
            />
            <Field
              id={`${prefix}-pp${i}-heat`}
              label={t("heating")}
              value={p.heating}
              onChange={(e) => setPrepayment(i, "heating", e.target.value)}
              inputMode="decimal"
            />
            <button
              type="button"
              className="mb-2 text-red-800 underline"
              onClick={() => setDraft({ ...draft, prepayments: draft.prepayments.filter((_, j) => j !== i) })}
            >
              {t("removePrepayment")}
            </button>
          </div>
        ))}
        <button
          type="button"
          className="text-brand-700 underline"
          onClick={() =>
            setDraft({
              ...draft,
              prepayments: [
                ...draft.prepayments,
                { validFrom: draft.prepayments.length === 0 ? draft.start : "", operatingCosts: "", heating: "" },
              ],
            })
          }
        >
          {t("addPrepayment")}
        </button>
      </fieldset>

      <fieldset className="space-y-2">
        <legend className="font-medium">{t("agreed")}</legend>
        <p className="text-sm text-slate-700">{t("agreedHint")}</p>
        <div className="grid gap-1 sm:grid-cols-2">
          {LEASE_ITEMS.map((c) => (
            <label key={c} className="flex items-center gap-2">
              <input
                type="checkbox"
                className="h-5 w-5"
                checked={draft.agreed.includes(c)}
                onChange={(e) =>
                  setDraft({
                    ...draft,
                    agreed: e.target.checked
                      ? LEASE_ITEMS.filter((x) => x === c || draft.agreed.includes(x))
                      : draft.agreed.filter((x) => x !== c),
                  })
                }
              />
              {tc(c)}
            </label>
          ))}
        </div>
      </fieldset>

      <div className="flex flex-wrap items-center justify-between gap-2">
        <SaveStatus state={state} />
        <div className="flex flex-wrap gap-4">
          {ended && (
            <button type="button" onClick={() => void anonymise()} className="text-brand-700 underline">
              {t("anonymise")}
            </button>
          )}
          <button type="button" onClick={remove} className="text-red-800 underline">
            {t("delete")}
          </button>
        </div>
      </div>
      {anonymiseError && <p className="text-sm text-red-800">{anonymiseError}</p>}
    </fieldset>
  );
}
