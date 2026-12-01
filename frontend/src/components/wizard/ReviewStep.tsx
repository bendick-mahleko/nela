"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Comparison } from "@/components/beta/Comparison";
import { SaveStatus } from "@/components/forms";
import { PeriodPicker } from "@/components/wizard/PeriodPicker";
import {
  browserApi,
  problemCode,
  type Calculation,
  type CalculationStatement,
  type CalculationWarning,
  type Period,
  type Traced,
} from "@/lib/api/browser";
import { cents, euro, euroOf, german, number } from "@/lib/format";
import { useAutosave } from "@/lib/useAutosave";

/** Wizard step "Entwurf prüfen" (UC-05 to UC-07, CA-02, CA-03, CA-07, CA-08). */
export function ReviewStep() {
  return <PeriodPicker>{(period) => <Review period={period} />}</PeriodPicker>;
}

function Review({ period }: { period: Period }) {
  const t = useTranslations("Review");
  const [calc, setCalc] = useState<Calculation | null>(null);
  const [failed, setFailed] = useState(false);

  const load = useCallback(async () => {
    const { data } = await browserApi.GET("/periods/{periodId}/calculation", {
      params: { path: { periodId: period.id } },
    });
    if (data) setCalc(data);
    else setFailed(true);
  }, [period.id]);

  useEffect(() => {
    let alive = true;
    browserApi
      .GET("/periods/{periodId}/calculation", { params: { path: { periodId: period.id } } })
      .then(({ data }) => {
        if (!alive) return;
        if (data) setCalc(data);
        else setFailed(true);
      });
    return () => {
      alive = false;
    };
  }, [period.id]);

  // Recalculate shortly after a change elsewhere in the app (another tab, the step before).
  useEffect(() => {
    let timer: ReturnType<typeof setTimeout> | null = null;
    const onFocus = () => {
      if (timer) clearTimeout(timer);
      timer = setTimeout(() => void load(), 300);
    };
    window.addEventListener("focus", onFocus);
    return () => {
      window.removeEventListener("focus", onFocus);
      if (timer) clearTimeout(timer);
    };
  }, [load]);

  if (failed) return <p role="alert">{t("failed")}</p>;
  if (!calc) return <p role="status">{t("calculating")}</p>;

  const names = Object.fromEntries(calc.statements.map((s) => [s.tenancyId, s.tenantNames.join(", ")]));
  return (
    <div className="flex flex-col gap-10">
      <Warnings calc={calc} periodId={period.id} locked={period.state !== "DRAFT"} onChange={load} />
      <Overview calc={calc} names={names} />
      <Landlord calc={calc} />
      <section aria-labelledby="statements-title" className="flex flex-col gap-6">
        <h2 id="statements-title" className="text-xl font-semibold">
          {t("statementsTitle")}
        </h2>
        {calc.statements.length === 0 && <p>{t("noStatements")}</p>}
        {calc.statements.map((s) => (
          <Statement key={s.tenancyId} statement={s} />
        ))}
      </section>
      <Surcharge period={period} calc={calc} onSaved={load} />
      <Comparison key={calc.inputHash} periodId={period.id} />
      <p className="text-sm text-slate-700" data-testid="calc-version">
        {t("version", { rules: calc.ruleSetVersion, engine: calc.engineVersion })}
      </p>
    </div>
  );
}

/** Where to fix what a warning is about. */
function fixLink(w: CalculationWarning): string | null {
  switch (w.targetKind) {
    case "COST":
      return `/abrechnung/kosten#cost-${w.targetId}`;
    case "UNIT":
    case "PROPERTY":
      return "/abrechnung/objekt";
    case "TENANCY":
      return "/abrechnung/mieter";
    case "HEATING":
      return "/abrechnung/verteilung#heizung";
    case "CO2":
      return "/abrechnung/verteilung#co2";
    case "SUGGESTION":
      return "#vorauszahlung";
    case "PERIOD":
      return "/abrechnung/kosten";
    default:
      return null;
  }
}

/** Blockers stop finalising (not calculating) and link to the field to fix; hints can be marked as read. */
function Warnings({
  calc,
  periodId,
  locked,
  onChange,
}: {
  calc: Calculation;
  periodId: string;
  locked: boolean;
  onChange: () => Promise<void>;
}) {
  const t = useTranslations("Review");
  const blockers = calc.warnings.filter((w) => w.severity === "BLOCKER");
  const hints = calc.warnings.filter((w) => w.severity === "HINT");
  const open = hints.filter((w) => !w.acknowledged).length;

  async function toggle(w: CalculationWarning) {
    if (w.acknowledged) {
      await browserApi.DELETE("/periods/{periodId}/acknowledgements", {
        params: { path: { periodId }, query: { code: w.code, subject: w.subject } },
      });
    } else {
      await browserApi.POST("/periods/{periodId}/acknowledgements", {
        params: { path: { periodId } },
        body: { code: w.code, subject: w.subject },
      });
    }
    await onChange();
  }

  return (
    <section aria-labelledby="warnings-title" className="flex flex-col gap-4">
      <h2 id="warnings-title" className="text-xl font-semibold">
        {t("warningsTitle")}
      </h2>
      <p
        data-testid="readiness"
        className={
          calc.hasBlockers
            ? "rounded border border-red-700 bg-red-50 px-4 py-3 text-red-900"
            : "rounded border border-green-700 bg-green-50 px-4 py-3 text-green-900"
        }
      >
        {calc.hasBlockers ? t("blocked", { count: blockers.length }) : t("ready")} {t("openHints", { count: open })}
      </p>
      {calc.warnings.length > 0 && (
        <ul className="space-y-2" data-testid="warnings">
          {[...blockers, ...hints].map((w) => {
            const link = fixLink(w);
            return (
              <li
                key={`${w.code}|${w.subject ?? ""}`}
                data-severity={w.severity}
                className={
                  w.severity === "BLOCKER"
                    ? "rounded border-l-4 border-red-700 bg-red-50 px-4 py-3"
                    : w.acknowledged
                      ? "rounded border-l-4 border-slate-300 bg-slate-50 px-4 py-3 text-slate-700"
                      : "rounded border-l-4 border-amber-600 bg-amber-50 px-4 py-3"
                }
              >
                <p>
                  <strong>{w.severity === "BLOCKER" ? t("blocker") : t("hint")}</strong> ({w.rule}): {w.message}
                </p>
                <div className="mt-2 flex flex-wrap gap-4">
                  {link && w.severity === "BLOCKER" && (
                    <Link className="text-brand-700 underline" href={link}>
                      {t("fix")}
                    </Link>
                  )}
                  {w.severity === "HINT" && !locked && (
                    <button
                      type="button"
                      className="text-brand-700 underline"
                      aria-pressed={w.acknowledged}
                      onClick={() => void toggle(w)}
                    >
                      {w.acknowledged ? t("unacknowledge") : t("acknowledge")}
                    </button>
                  )}
                  {link && w.severity === "HINT" && (
                    <Link className="text-brand-700 underline" href={link}>
                      {t("show")}
                    </Link>
                  )}
                </div>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}

/** An amount with its formula (design decision N7): on hover, and on tap or Enter for everyone else. */
function Amount({ value }: { value: Traced }) {
  const t = useTranslations("Review");
  if (!value.formula) return <span>{euroOf(value.amount)}</span>;
  return (
    <details className="inline-block text-right" title={value.formula}>
      <summary
        className="cursor-help underline decoration-dotted"
        aria-label={t("traceOf", { amount: euroOf(value.amount) })}
      >
        {euroOf(value.amount)}
      </summary>
      <p className="mt-1 max-w-xs text-left text-sm whitespace-normal text-slate-700">{value.formula}</p>
    </details>
  );
}

/** Tenant, vacancy and landlord shares of every cost side by side (CA-02, CA-03). */
function Overview({ calc, names }: { calc: Calculation; names: Record<string, string> }) {
  const t = useTranslations("Review");
  const tenancies = calc.statements.map((s) => s.tenancyId);
  if (calc.costs.length === 0) return null;
  return (
    <section aria-labelledby="overview-title" className="flex flex-col gap-3">
      <h2 id="overview-title" className="text-xl font-semibold">
        {t("overviewTitle")}
      </h2>
      <div className="overflow-x-auto" role="region" aria-labelledby="overview-title" tabIndex={0}>
        <table className="min-w-full border-collapse text-sm" data-testid="cost-overview">
          <thead>
            <tr className="border-b border-slate-400 text-left">
              <th scope="col" className="py-2 pr-4">
                {t("cost")}
              </th>
              <th scope="col" className="py-2 pr-4 text-right">
                {t("total")}
              </th>
              {tenancies.map((id) => (
                <th key={id} scope="col" className="py-2 pr-4 text-right">
                  {names[id]}
                </th>
              ))}
              <th scope="col" className="py-2 pr-4 text-right">
                {t("vacancy")}
              </th>
              <th scope="col" className="py-2 text-right">
                {t("landlord")}
              </th>
            </tr>
          </thead>
          <tbody>
            {calc.costs.map((c) => (
              <tr key={c.costId} className="border-b border-slate-200">
                <th scope="row" className="py-2 pr-4 text-left font-normal">
                  {c.description}
                </th>
                <td className="py-2 pr-4 text-right whitespace-nowrap">{euroOf(c.total)}</td>
                {tenancies.map((id) => (
                  <td key={id} className="py-2 pr-4 text-right whitespace-nowrap">
                    {c.tenants[id] ? euroOf(c.tenants[id]) : "–"}
                  </td>
                ))}
                <td className="py-2 pr-4 text-right whitespace-nowrap">{euroOf(c.vacancy)}</td>
                <td className="py-2 text-right whitespace-nowrap">{euroOf(c.landlord)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}

/** The landlord summary (OD-05): it always adds up. */
function Landlord({ calc }: { calc: Calculation }) {
  const t = useTranslations("Review");
  const l = calc.landlord;
  const rows: [string, string][] = [
    [t("landlordTotal"), l.totalCosts],
    [t("landlordRecovered"), l.recoveredFromTenants],
    [t("landlordVacancy"), l.vacancy],
    [t("landlordNonPassable"), l.nonPassable],
    [t("landlordNotAgreed"), l.notAgreed],
    [t("landlordUnallocated"), l.unallocated],
    [t("landlordCo2"), l.co2],
    [t("landlordRounding"), l.roundingDifference],
  ];
  return (
    <section aria-labelledby="landlord-title" className="flex flex-col gap-3">
      <h2 id="landlord-title" className="text-xl font-semibold">
        {t("landlordTitle")}
      </h2>
      <dl className="grid max-w-md grid-cols-[1fr_auto] gap-x-6 gap-y-1" data-testid="landlord-summary">
        {rows.map(([label, value]) => (
          <div key={label} className="contents">
            <dt>{label}</dt>
            <dd className="text-right whitespace-nowrap">{euroOf(value)}</dd>
          </div>
        ))}
        <dt className="border-t border-slate-400 pt-1 font-semibold">{t("landlordShare")}</dt>
        <dd className="border-t border-slate-400 pt-1 text-right font-semibold whitespace-nowrap">
          {euroOf(l.landlordShare)}
        </dd>
      </dl>
    </section>
  );
}

/** One tenant's draft statement with every BR-09 field: item total, key, share, prepayments, balance. */
function Statement({ statement: s }: { statement: CalculationStatement }) {
  const t = useTranslations("Review");
  const balance = cents(s.balance.amount);
  const headingId = `statement-${s.tenancyId}`;
  return (
    <article aria-labelledby={headingId} className="rounded border border-slate-300 p-4" data-testid="statement">
      <h3 id={headingId} className="text-lg font-semibold">
        {s.unitName} · {s.tenantNames.join(", ")}
      </h3>
      <p className="text-sm text-slate-700">
        {t("billed", { from: german(s.billedFrom), to: german(s.billedTo), days: s.days })}
      </p>
      <div className="mt-3 overflow-x-auto" role="region" aria-labelledby={headingId} tabIndex={0}>
        <table className="min-w-full border-collapse text-sm">
          <thead>
            <tr className="border-b border-slate-400 text-left">
              <th scope="col" className="py-2 pr-4">
                {t("cost")}
              </th>
              <th scope="col" className="py-2 pr-4 text-right">
                {t("itemTotal")}
              </th>
              <th scope="col" className="py-2 pr-4">
                {t("key")}
              </th>
              <th scope="col" className="py-2 text-right">
                {t("share")}
              </th>
            </tr>
          </thead>
          <tbody>
            {s.lines.map((l) => (
              <tr key={l.costId} className="border-b border-slate-200 align-top">
                <th scope="row" className="py-2 pr-4 text-left font-normal">
                  {l.description}
                </th>
                <td className="py-2 pr-4 text-right whitespace-nowrap">{euroOf(l.itemTotal)}</td>
                <td className="py-2 pr-4">
                  {l.keyLabel}: {number(l.tenantKeyValue)} {l.keyUnit}
                  {l.totalKeyValue ? ` ${t("of")} ${number(l.totalKeyValue)} ${l.keyUnit}` : ""}
                  {l.tenantDays != null ? `, ${t("days", { days: l.tenantDays, total: l.periodDays })}` : ""}
                </td>
                <td className="py-2 text-right whitespace-nowrap">
                  <Amount value={l.share} />
                </td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            <tr>
              <th scope="row" colSpan={3} className="py-2 pr-4 text-left">
                {t("operatingCosts")}
              </th>
              <td className="py-2 text-right whitespace-nowrap">{euroOf(s.operatingCosts)}</td>
            </tr>
          </tfoot>
        </table>
      </div>

      {s.heating && (
        <div className="mt-4 rounded bg-slate-50 p-3" data-testid="heating-block">
          <h4 className="font-semibold">
            {t("heatingTitle", { provider: s.heating.provider ?? t("meteringService") })}
          </h4>
          <dl className="grid grid-cols-[1fr_auto] gap-x-6 text-sm">
            <dt>{t("heating")}</dt>
            <dd className="text-right">{euroOf(s.heating.heating)}</dd>
            <dt>{t("hotWater")}</dt>
            <dd className="text-right">{euroOf(s.heating.hotWater)}</dd>
            {s.co2 && (
              <>
                <dt>{t("co2Relief", { model: s.co2.model })}</dt>
                <dd className="text-right">
                  − <Amount value={s.co2.relief} />
                </dd>
              </>
            )}
            <dt className="font-medium">{t("heatingCosts")}</dt>
            <dd className="text-right font-medium">
              {s.co2 ? euroOf(s.heatingCosts) : <Amount value={s.heating.total} />}
            </dd>
          </dl>
          {s.heating.splitByDays && <p className="mt-1 text-sm text-slate-700">{t("splitByDays")}</p>}
        </div>
      )}

      <dl className="mt-4 grid max-w-md grid-cols-[1fr_auto] gap-x-6 gap-y-1">
        <dt>{t("totalCosts")}</dt>
        <dd className="text-right">{euroOf(s.totalCosts)}</dd>
        <dt>{t("prepayments")}</dt>
        <dd className="text-right">
          − <Amount value={s.prepayments} />
        </dd>
        <dt className="border-t border-slate-400 pt-1 font-semibold">
          {balance > BigInt(0) ? t("toPay") : t("refund")}
        </dt>
        <dd className="border-t border-slate-400 pt-1 text-right font-semibold" data-testid="balance">
          <Amount
            value={{
              amount: balance < BigInt(0) ? s.balance.amount.slice(1) : s.balance.amount,
              formula: s.balance.formula,
            }}
          />
        </dd>
      </dl>

      {s.labour.length > 0 && (
        <p className="mt-3 text-sm text-slate-700">
          {t("labour", { amount: euro(s.labour.reduce((sum, l) => sum + cents(l.amount), BigInt(0))) })}
        </p>
      )}
      {s.suggestion && (
        <p className="mt-3" data-testid="suggestion">
          {t("suggestion", {
            operating: euroOf(s.suggestion.suggestedOperatingCosts),
            heating: euroOf(s.suggestion.suggestedHeating),
            currentOperating: euroOf(s.suggestion.currentOperatingCosts),
            currentHeating: euroOf(s.suggestion.currentHeating),
          })}
        </p>
      )}
    </article>
  );
}

/** The surcharge on the suggested new prepayments, 0 to 10 % (CA-08); saved with the period. */
function Surcharge({ period, calc, onSaved }: { period: Period; calc: Calculation; onSaved: () => Promise<void> }) {
  const t = useTranslations("Review");
  const [value, setValue] = useState(Number(period.surchargePercent));
  const etag = useRef(`"${period.version}"`);
  const percent = useMemo(() => value.toFixed(2), [value]);
  const locked = period.state !== "DRAFT";

  const save = useCallback(
    async (surcharge: string): Promise<string | null> => {
      // Read the period first: the distribution step may have changed it since this page loaded.
      const current = await browserApi.GET("/periods/{periodId}", { params: { path: { periodId: period.id } } });
      if (!current.data) return problemCode(current.error);
      etag.current = current.response.headers.get("ETag") ?? etag.current;
      const { data, error, response } = await browserApi.PATCH("/periods/{periodId}", {
        params: { path: { periodId: period.id }, header: { "If-Match": etag.current } },
        body: {
          co2Cost: current.data.co2Cost,
          co2EmissionsKg: current.data.co2EmissionsKg,
          surchargePercent: surcharge,
          heatingCostSplit: current.data.heatingCostSplit,
        },
      });
      if (error || !data) return problemCode(error);
      etag.current = response.headers.get("ETag") ?? etag.current;
      await onSaved();
      return null;
    },
    [period.id, onSaved],
  );
  const { state } = useAutosave(percent, !locked, save, 500);
  if (!calc.statements.some((s) => s.suggestion)) return null;

  return (
    <section id="vorauszahlung" aria-labelledby="surcharge-title" className="flex scroll-mt-4 flex-col gap-3">
      <h2 id="surcharge-title" className="text-xl font-semibold">
        {t("surchargeTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("surchargeHelp")}</p>
      <label htmlFor="surcharge" className="font-medium">
        {t("surchargeLabel", { percent: value.toLocaleString("de-DE") })}
      </label>
      <input
        id="surcharge"
        type="range"
        min={0}
        max={10}
        step={0.5}
        value={value}
        disabled={locked}
        aria-valuetext={`${value.toLocaleString("de-DE")} %`}
        onChange={(e) => setValue(Number(e.target.value))}
        className="max-w-sm accent-brand-700"
      />
      <SaveStatus state={state} id="surcharge-save" />
    </section>
  );
}
