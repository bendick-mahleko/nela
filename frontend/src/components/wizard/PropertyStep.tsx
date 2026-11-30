"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useRef, useState } from "react";
import { Field, SaveStatus, SelectField } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode, type Property, type RentalUnit } from "@/lib/api/browser";
import { toApiDecimal, toGermanDecimal } from "@/lib/decimal";
import { useAutosave } from "@/lib/useAutosave";

const HEATING = ["CENTRAL", "FLOOR", "DISTRICT", "NONE"] as const;
const ENERGY = [
  "ERDGAS",
  "HEIZOEL",
  "FLUESSIGGAS",
  "FERNWAERME",
  "KOHLE",
  "HOLZ_PELLETS",
  "WAERMEPUMPE",
  "STROM",
] as const;

/** Wizard step "Objekt und Wohnungen" (UC-01, PT-01, PT-02): everything is saved automatically (NF-03). */
export function PropertyStep() {
  const [loaded, setLoaded] = useState(false);
  const [property, setProperty] = useState<Property | null>(null);
  const [units, setUnits] = useState<{ key: string; unit: RentalUnit | null }[]>([]);

  const reloadProperty = useCallback(async (id: string) => {
    const { data } = await browserApi.GET("/properties/{propertyId}", { params: { path: { propertyId: id } } });
    if (data) setProperty(data);
  }, []);

  useEffect(() => {
    (async () => {
      const { data } = await browserApi.GET("/properties");
      const first = data?.[0] ?? null;
      setProperty(first);
      if (first) {
        const u = await browserApi.GET("/properties/{propertyId}/units", {
          params: { path: { propertyId: first.id } },
        });
        setUnits((u.data ?? []).map((unit) => ({ key: unit.id, unit })));
      }
      setLoaded(true);
    })();
  }, []);

  if (!loaded) return null;
  return (
    <div className="flex flex-col gap-8">
      <PropertyForm initial={property} onSaved={setProperty} />
      {property && (
        <UnitsSection
          property={property}
          units={units}
          setUnits={setUnits}
          onChanged={() => reloadProperty(property.id)}
        />
      )}
    </div>
  );
}

type PropertyDraft = {
  street: string;
  postalCode: string;
  city: string;
  totalLivingArea: string;
  heatingType: string;
  energySource: string;
  heatingInstalledOn: string;
};

function PropertyForm({ initial, onSaved }: { initial: Property | null; onSaved: (p: Property) => void }) {
  const t = useTranslations("Property");
  const [draft, setDraft] = useState<PropertyDraft>({
    street: initial?.street ?? "",
    postalCode: initial?.postalCode ?? "",
    city: initial?.city ?? "",
    totalLivingArea: toGermanDecimal(initial?.totalLivingArea),
    heatingType: initial?.heatingType ?? "",
    energySource: initial?.energySource ?? "",
    heatingInstalledOn: initial?.heatingInstalledOn ?? "",
  });
  const id = useRef(initial?.id ?? null);
  const etag = useRef<string | null>(initial ? `"${initial.version}"` : null);
  const createKey = useRef(idempotencyKey());
  const area = toApiDecimal(draft.totalLivingArea);
  const valid =
    draft.street.trim() !== "" && /^[0-9]{5}$/.test(draft.postalCode) && draft.city.trim() !== "" && area !== null;

  const save = useCallback(
    async (d: PropertyDraft): Promise<string | null> => {
      const body = {
        street: d.street,
        postalCode: d.postalCode,
        city: d.city,
        totalLivingArea: toApiDecimal(d.totalLivingArea) ?? "0",
        heatingType: (d.heatingType || undefined) as Property["heatingType"],
        energySource: (d.energySource || undefined) as Property["energySource"],
        heatingInstalledOn: d.heatingInstalledOn || undefined,
      };
      const result = id.current
        ? await browserApi.PATCH("/properties/{propertyId}", {
            params: { path: { propertyId: id.current }, header: { "If-Match": etag.current ?? "" } },
            body,
          })
        : await browserApi.POST("/properties", { params: { header: { "Idempotency-Key": createKey.current } }, body });
      if (result.error || !result.data) return problemCode(result.error);
      id.current = result.data.id;
      etag.current = `"${result.data.version}"`;
      onSaved(result.data);
      return null;
    },
    [onSaved],
  );
  const { state, flush } = useAutosave(draft, valid, save);
  const set = (field: keyof PropertyDraft) => (e: { target: { value: string } }) =>
    setDraft({ ...draft, [field]: e.target.value });

  return (
    <section aria-labelledby="property-title" className="space-y-4" onBlur={flush}>
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h2 id="property-title" className="text-xl font-semibold">
          {t("heading")}
        </h2>
        <SaveStatus state={state} />
      </div>
      <div className="grid gap-4 sm:grid-cols-2">
        <Field
          id="street"
          label={t("street")}
          value={draft.street}
          onChange={set("street")}
          autoComplete="street-address"
          required
        />
        <Field
          id="postalCode"
          label={t("postalCode")}
          value={draft.postalCode}
          onChange={set("postalCode")}
          inputMode="numeric"
          maxLength={5}
          required
        />
        <Field id="city" label={t("city")} value={draft.city} onChange={set("city")} required />
        <Field
          id="totalLivingArea"
          label={t("totalArea")}
          hint={t("totalAreaHint")}
          value={draft.totalLivingArea}
          onChange={set("totalLivingArea")}
          inputMode="decimal"
          required
        />
        <SelectField
          id="heatingType"
          label={t("heatingType")}
          hint={t("heatingTypeHint")}
          value={draft.heatingType}
          onChange={set("heatingType")}
        >
          <option value="">{t("choose")}</option>
          {HEATING.map((h) => (
            <option key={h} value={h}>
              {t(`heating.${h}`)}
            </option>
          ))}
        </SelectField>
        <SelectField
          id="energySource"
          label={t("energySource")}
          hint={t("energySourceHint")}
          value={draft.energySource}
          onChange={set("energySource")}
        >
          <option value="">{t("choose")}</option>
          {ENERGY.map((e) => (
            <option key={e} value={e}>
              {t(`energy.${e}`)}
            </option>
          ))}
        </SelectField>
        <Field
          id="heatingInstalledOn"
          type="date"
          label={t("installedOn")}
          hint={t("installedOnHint")}
          value={draft.heatingInstalledOn}
          onChange={set("heatingInstalledOn")}
        />
      </div>
    </section>
  );
}

function UnitsSection({
  property,
  units,
  setUnits,
  onChanged,
}: {
  property: Property;
  units: { key: string; unit: RentalUnit | null }[];
  setUnits: (u: { key: string; unit: RentalUnit | null }[]) => void;
  onChanged: () => void;
}) {
  const t = useTranslations("Property");
  const check = property.areaCheck;
  return (
    <section aria-labelledby="units-title" className="space-y-4">
      <h2 id="units-title" className="text-xl font-semibold">
        {t("unitsHeading")}
      </h2>
      <p>{t("unitsIntro")}</p>
      {property.unitCount > 0 && (
        <p
          role="status"
          data-testid="area-check"
          data-status={check.status}
          className={
            check.status === "OK"
              ? "rounded border border-brand-600 bg-brand-50 px-4 py-2"
              : "rounded border border-amber-700 bg-amber-50 px-4 py-2 text-amber-900"
          }
        >
          {check.status === "OK"
            ? t("areaOk")
            : t("areaMismatch", {
                units: toGermanDecimal(check.unitsLivingArea),
                total: toGermanDecimal(property.totalLivingArea),
              })}
        </p>
      )}
      <ol className="space-y-4">
        {units.map((row, i) => (
          <li key={row.key}>
            <UnitRow
              propertyId={property.id}
              number={i + 1}
              initial={row.unit}
              onSaved={onChanged}
              onDeleted={() => {
                setUnits(units.filter((u) => u.key !== row.key));
                onChanged();
              }}
            />
          </li>
        ))}
      </ol>
      <button
        type="button"
        onClick={() => setUnits([...units, { key: crypto.randomUUID(), unit: null }])}
        className="rounded border border-brand-700 px-4 py-2 font-semibold text-brand-700 hover:bg-brand-50"
      >
        {t("addUnit")}
      </button>
    </section>
  );
}

type UnitDraft = { name: string; floor: string; livingArea: string; occupants: string };

function UnitRow({
  propertyId,
  number,
  initial,
  onSaved,
  onDeleted,
}: {
  propertyId: string;
  number: number;
  initial: RentalUnit | null;
  onSaved: () => void;
  onDeleted: () => void;
}) {
  const t = useTranslations("Property");
  const [draft, setDraft] = useState<UnitDraft>({
    name: initial?.name ?? "",
    floor: initial?.floor ?? "",
    livingArea: toGermanDecimal(initial?.livingArea),
    occupants: initial ? String(initial.occupants) : "1",
  });
  const [blocked, setBlocked] = useState(false);
  const id = useRef(initial?.id ?? null);
  const etag = useRef<string | null>(initial ? `"${initial.version}"` : null);
  const createKey = useRef(idempotencyKey());
  const valid =
    draft.name.trim() !== "" && toApiDecimal(draft.livingArea) !== null && /^[0-9]{1,2}$/.test(draft.occupants);

  const save = useCallback(
    async (d: UnitDraft): Promise<string | null> => {
      const body = {
        name: d.name,
        floor: d.floor || undefined,
        livingArea: toApiDecimal(d.livingArea) ?? "0",
        occupants: Number(d.occupants),
        ownershipShare: initial?.ownershipShare,
        customKeys: initial?.customKeys,
      };
      const result = id.current
        ? await browserApi.PATCH("/units/{unitId}", {
            params: { path: { unitId: id.current }, header: { "If-Match": etag.current ?? "" } },
            body,
          })
        : await browserApi.POST("/properties/{propertyId}/units", {
            params: { path: { propertyId }, header: { "Idempotency-Key": createKey.current } },
            body,
          });
      if (result.error || !result.data) return problemCode(result.error);
      id.current = result.data.id;
      etag.current = `"${result.data.version}"`;
      onSaved();
      return null;
    },
    [propertyId, initial, onSaved],
  );
  const { state, flush } = useAutosave(draft, valid, save);
  const set = (field: keyof UnitDraft) => (e: { target: { value: string } }) =>
    setDraft({ ...draft, [field]: e.target.value });
  const prefix = `unit-${number}`;

  async function remove() {
    if (!id.current) return onDeleted();
    const { error } = await browserApi.DELETE("/units/{unitId}", { params: { path: { unitId: id.current } } });
    if (error) return setBlocked(problemCode(error) === "UNIT_HAS_TENANCIES");
    onDeleted();
  }

  return (
    <fieldset className="space-y-3 rounded border border-slate-300 p-4" onBlur={flush}>
      <legend className="px-1 font-semibold">{t("unitLabel", { number })}</legend>
      <div className="grid gap-4 sm:grid-cols-4">
        <Field
          id={`${prefix}-name`}
          label={t("unitName")}
          hint={t("unitNameHint")}
          value={draft.name}
          onChange={set("name")}
          required
        />
        <Field id={`${prefix}-floor`} label={t("floor")} value={draft.floor} onChange={set("floor")} />
        <Field
          id={`${prefix}-area`}
          label={t("livingArea")}
          value={draft.livingArea}
          onChange={set("livingArea")}
          inputMode="decimal"
          required
        />
        <Field
          id={`${prefix}-occupants`}
          label={t("occupants")}
          hint={t("occupantsHint")}
          value={draft.occupants}
          onChange={set("occupants")}
          inputMode="numeric"
          required
        />
      </div>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <SaveStatus state={state} />
        <button type="button" onClick={remove} className="text-red-800 underline">
          {t("deleteUnit")}
        </button>
      </div>
      {blocked && <p role="alert">{t("deleteBlocked")}</p>}
    </fieldset>
  );
}
