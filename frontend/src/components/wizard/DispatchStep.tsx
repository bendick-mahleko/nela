"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { ErrorAlert, Field, SaveStatus, SelectField } from "@/components/forms";
import { BetaCodeForm } from "@/components/beta/BetaLink";
import { PeriodPicker } from "@/components/wizard/PeriodPicker";
import {
  browserApi,
  idempotencyKey,
  problemCode,
  type Period,
  type StatementSettings,
  type StatementSettingsView,
  type BillingState,
  type StatementVersion,
  type TenantStatementInfo,
  type ObjectionInput,
  type ObjectionOutcome,
} from "@/lib/api/browser";
import { cents, euro, euroOf, german } from "@/lib/format";
import { useAutosave } from "@/lib/useAutosave";

/** Wizard step "Abschließen und versenden" (UC-08, UC-09, OD-01 to OD-05, NF-06). */
export function DispatchStep() {
  return <PeriodPicker>{(period) => <Dispatch initial={period} />}</PeriodPicker>;
}

function Dispatch({ initial }: { initial: Period }) {
  const t = useTranslations("Dispatch");
  const [period, setPeriod] = useState(initial);
  const [settings, setSettings] = useState<StatementSettingsView | null>(null);
  const [versions, setVersions] = useState<StatementVersion[] | null>(null);
  const [owner, setOwner] = useState(true);
  const [billing, setBilling] = useState<BillingState | null>(null);

  const loadVersions = useCallback(async () => {
    const { data } = await browserApi.GET("/periods/{periodId}/statements", {
      params: { path: { periodId: initial.id } },
    });
    setVersions(data ?? []);
  }, [initial.id]);

  useEffect(() => {
    let alive = true;
    (async () => {
      const [s, v, session, b] = await Promise.all([
        browserApi.GET("/statement-settings"),
        browserApi.GET("/periods/{periodId}/statements", { params: { path: { periodId: initial.id } } }),
        browserApi.GET("/auth/session"),
        browserApi.GET("/billing"),
      ]);
      if (!alive) return;
      setBilling(b.data ?? null);
      setSettings(s.data ?? null);
      setVersions(v.data ?? []);
      setOwner(session.data?.role !== "HELPER");
    })();
    return () => {
      alive = false;
    };
  }, [initial.id]);

  const refreshPeriod = useCallback(async () => {
    const { data } = await browserApi.GET("/periods/{periodId}", { params: { path: { periodId: initial.id } } });
    if (data) setPeriod(data);
    await loadVersions();
  }, [initial.id, loadVersions]);

  if (!settings || !versions) return null;
  const latest = versions[0];
  return (
    <div className="flex flex-col gap-10">
      <p className="max-w-prose rounded border border-slate-300 bg-slate-50 px-4 py-3" data-testid="deadline">
        {t("deadline", { due: german(period.statementDue) })}
      </p>
      {!owner && <p className="rounded border border-slate-400 px-4 py-3">{t("ownerOnly")}</p>}
      {billing && <LicencePanel billing={billing} owner={owner} />}
      <SenderForm initial={settings} onSaved={setSettings} locked={!owner} />
      {period.state === "DRAFT" ? (
        <FinalisePanel
          period={period}
          settings={settings}
          owner={owner}
          licensed={billing?.licensed ?? true}
          correcting={!!latest}
          onFinalised={refreshPeriod}
        />
      ) : (
        latest && <VersionPanel key={latest.id} summary={latest} owner={owner} onReopened={refreshPeriod} />
      )}
      {versions.length > (period.state === "DRAFT" ? 0 : 1) && (
        <section aria-labelledby="earlier-title" className="flex flex-col gap-3">
          <h2 id="earlier-title" className="text-xl font-semibold">
            {t("earlierTitle")}
          </h2>
          <ul className="space-y-2">
            {versions.slice(period.state === "DRAFT" ? 0 : 1).map((v) => (
              <li key={v.id}>
                <details>
                  <summary className="cursor-pointer">
                    {t("versionLabel", { number: v.number, kind: v.kind, date: dateTime(v.finalisedAt) })}
                  </summary>
                  <Documents version={v} />
                </details>
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}

function dateTime(iso: string): string {
  return new Date(iso).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "short", timeZone: "Europe/Berlin" });
}

type SenderDraft = Omit<StatementSettings, "email" | "phone" | "iban" | "accountHolder" | "bankName"> & {
  email: string;
  phone: string;
  iban: string;
  accountHolder: string;
  bankName: string;
};

/** Sender and bank details printed on the letters; frozen into each statement when it is finalised. */
function SenderForm({
  initial,
  onSaved,
  locked,
}: {
  initial: StatementSettingsView;
  onSaved: (s: StatementSettingsView) => void;
  locked: boolean;
}) {
  const t = useTranslations("Dispatch");
  const etag = useRef(`"${initial.version}"`);
  const [draft, setDraft] = useState<SenderDraft>({
    senderName: initial.senderName,
    street: initial.street,
    postalCode: initial.postalCode,
    city: initial.city,
    email: initial.email ?? "",
    phone: initial.phone ?? "",
    iban: initial.iban ?? "",
    accountHolder: initial.accountHolder ?? "",
    bankName: initial.bankName ?? "",
    traceAppendix: initial.traceAppendix,
  });
  const save = useCallback(
    async (d: SenderDraft): Promise<string | null> => {
      const body: StatementSettings = {
        ...d,
        email: d.email || undefined,
        phone: d.phone || undefined,
        iban: d.iban || undefined,
        accountHolder: d.accountHolder || undefined,
        bankName: d.bankName || undefined,
      };
      const { data, error } = await browserApi.PUT("/statement-settings", {
        params: { header: { "If-Match": etag.current } },
        body,
      });
      if (error || !data) return problemCode(error);
      etag.current = `"${data.version}"`;
      onSaved(data);
      return null;
    },
    [onSaved],
  );
  const { state, flush } = useAutosave(draft, !locked, save);
  const field = (key: keyof SenderDraft, label: string, extra: Record<string, unknown> = {}) => (
    <Field
      id={`sender-${key}`}
      label={label}
      value={draft[key] as string}
      onChange={(e) => setDraft((d) => ({ ...d, [key]: e.target.value }))}
      {...extra}
    />
  );

  return (
    <section aria-labelledby="sender-title" className="flex flex-col gap-4">
      <h2 id="sender-title" className="text-xl font-semibold">
        {t("senderTitle")}
      </h2>
      <p className="max-w-prose text-slate-800">{t("senderHelp")}</p>
      <fieldset className="grid gap-4 sm:grid-cols-2" onBlur={flush} disabled={locked}>
        <legend className="sr-only">{t("senderTitle")}</legend>
        {field("senderName", t("senderName"), { autoComplete: "name" })}
        {field("street", t("street"), { autoComplete: "street-address" })}
        {field("postalCode", t("postalCode"), { autoComplete: "postal-code", inputMode: "numeric" })}
        {field("city", t("city"), { autoComplete: "address-level2" })}
        {field("email", t("email"), { type: "email", autoComplete: "email" })}
        {field("phone", t("phone"), { type: "tel", autoComplete: "tel" })}
        {field("iban", t("iban"), { hint: t("ibanHint") })}
        {field("accountHolder", t("accountHolder"))}
        {field("bankName", t("bankName"))}
        <label htmlFor="sender-trace" className="flex items-center gap-2 sm:col-span-2">
          <input
            id="sender-trace"
            type="checkbox"
            className="h-5 w-5"
            checked={draft.traceAppendix}
            onChange={(e) => setDraft((d) => ({ ...d, traceAppendix: e.target.checked }))}
          />
          {t("traceAppendix")}
        </label>
        <div className="sm:col-span-2">
          <SaveStatus state={state} id="sender-save" />
        </div>
      </fieldset>
    </section>
  );
}

/** Finalising (UC-08): only without blockers and with a sender; afterwards nothing can change. */
function FinalisePanel({
  period,
  settings,
  owner,
  licensed,
  correcting,
  onFinalised,
}: {
  period: Period;
  settings: StatementSettingsView;
  owner: boolean;
  licensed: boolean;
  correcting: boolean;
  onFinalised: () => Promise<void>;
}) {
  const t = useTranslations("Dispatch");
  const [blockers, setBlockers] = useState<number | null>(null);
  const [confirm, setConfirm] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const key = useRef(idempotencyKey());

  useEffect(() => {
    let alive = true;
    browserApi
      .GET("/periods/{periodId}/calculation", { params: { path: { periodId: period.id } } })
      .then(({ data }) => {
        if (alive) setBlockers(data ? data.warnings.filter((w) => w.severity === "BLOCKER").length : null);
      });
    return () => {
      alive = false;
    };
  }, [period.id]);

  async function finalise(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    const { error: problem } = await browserApi.POST("/periods/{periodId}/finalise", {
      params: { path: { periodId: period.id }, header: { "Idempotency-Key": key.current } },
    });
    setBusy(false);
    if (problem) {
      key.current = idempotencyKey();
      return setError(t(`finaliseError.${knownFinaliseError(problemCode(problem))}`));
    }
    await onFinalised();
  }

  const ready = blockers === 0 && settings.complete && licensed;
  return (
    <section aria-labelledby="finalise-title" className="flex flex-col gap-4">
      <h2 id="finalise-title" className="text-xl font-semibold">
        {correcting ? t("finaliseCorrectionTitle") : t("finaliseTitle")}
      </h2>
      {blockers !== null && blockers > 0 && (
        <p className="rounded border border-red-700 bg-red-50 px-4 py-3 text-red-900" data-testid="finalise-blocked">
          {t("blocked", { count: blockers })}{" "}
          <Link className="underline" href="/abrechnung/pruefen">
            {t("toReview")}
          </Link>
        </p>
      )}
      {!settings.complete && (
        <p className="rounded border border-amber-600 bg-amber-50 px-4 py-3">{t("senderMissing")}</p>
      )}
      {!licensed && <p className="rounded border border-amber-600 bg-amber-50 px-4 py-3">{t("licenceMissing")}</p>}
      <p className="max-w-prose text-slate-800">{t("finaliseHelp")}</p>
      {owner && (
        <form onSubmit={finalise} className="flex flex-col gap-3">
          <label htmlFor="finalise-confirm" className="flex items-center gap-2">
            <input
              id="finalise-confirm"
              type="checkbox"
              className="h-5 w-5"
              checked={confirm}
              disabled={!ready}
              onChange={(e) => setConfirm(e.target.checked)}
            />
            {t("finaliseConfirm")}
          </label>
          <ErrorAlert message={error} />
          <div>
            <button
              type="submit"
              disabled={!ready || !confirm || busy}
              aria-busy={busy}
              className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
            >
              {t("finalise")}
            </button>
          </div>
        </form>
      )}
    </section>
  );
}

const FINALISE_ERRORS = [
  "PERIOD_HAS_BLOCKERS",
  "SENDER_MISSING",
  "PERIOD_NOT_DRAFT",
  "FORBIDDEN",
  "LICENCE_REQUIRED",
  "COST_DRAFTS_OPEN",
];

/** AC-02: calculating is free; finalising needs the annual licence (Stripe Checkout). */
function LicencePanel({ billing, owner }: { billing: BillingState; owner: boolean }) {
  const t = useTranslations("Dispatch");
  const [error, setError] = useState<string | null>(null);
  if (!billing.enabled) return null;

  async function go(kind: "checkout" | "portal") {
    setError(null);
    const { data, error: problem } =
      kind === "checkout"
        ? await browserApi.POST("/billing/checkout", { params: { header: { "Idempotency-Key": idempotencyKey() } } })
        : await browserApi.POST("/billing/portal");
    if (problem || !data) return setError(t("licenceError"));
    window.location.assign(data.url);
  }

  return (
    <section aria-labelledby="licence-title" className="flex flex-col gap-3" data-testid="licence">
      <h2 id="licence-title" className="text-xl font-semibold">
        {t("licenceTitle")}
      </h2>
      {billing.licensed ? (
        <p>{t("licenceActive", { until: billing.licenceUntil ? german(billing.licenceUntil) : "" })}</p>
      ) : (
        <p>
          {t(billing.priceModel === "PER_UNIT" ? "licenceOfferPerUnit" : "licenceOfferFlat", {
            units: billing.quantity,
          })}
        </p>
      )}
      {owner && (
        <div>
          {billing.licensed ? (
            <button
              type="button"
              className="rounded border border-slate-500 px-4 py-2"
              onClick={() => void go("portal")}
            >
              {t("licencePortal")}
            </button>
          ) : (
            <div className="flex flex-col gap-4">
              <div>
                <button
                  type="button"
                  className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900"
                  onClick={() => void go("checkout")}
                >
                  {t("licenceBuy")}
                </button>
              </div>
              <BetaCodeForm onRedeemed={() => window.location.reload()} />
            </div>
          )}
        </div>
      )}
      <ErrorAlert message={error} />
    </section>
  );
}

/** AC-04: start the following period; master data stays, last year's keys are suggested. */
function NextYear({ periodId }: { periodId: string }) {
  const t = useTranslations("Dispatch");
  const router = useRouter();
  const [error, setError] = useState<string | null>(null);
  const key = useRef(idempotencyKey());

  async function start() {
    setError(null);
    const { error: problem } = await browserApi.POST("/periods/{periodId}/next", {
      params: { path: { periodId }, header: { "Idempotency-Key": key.current } },
    });
    if (problem) {
      key.current = idempotencyKey();
      const code = problemCode(problem);
      return setError(t(`nextError.${["NO_RULE_SET", "PERIOD_OVERLAP"].includes(code) ? code : "generic"}`));
    }
    router.push("/abrechnung/kosten");
  }

  return (
    <div className="flex flex-col gap-2">
      <h3 className="text-lg font-semibold">{t("nextTitle")}</h3>
      <p className="max-w-prose text-slate-800">{t("nextHelp")}</p>
      <div>
        <button type="button" className="rounded border border-slate-500 px-4 py-2" onClick={() => void start()}>
          {t("nextStart")}
        </button>
      </div>
      <ErrorAlert message={error} />
    </div>
  );
}
function knownFinaliseError(code: string) {
  return FINALISE_ERRORS.includes(code) ? code : "generic";
}

/** The newest version: documents, delivery per tenant (OD-04) and the way to a correction (NF-06). */
function VersionPanel({
  summary,
  owner,
  onReopened,
}: {
  summary: StatementVersion;
  owner: boolean;
  onReopened: () => Promise<void>;
}) {
  const t = useTranslations("Dispatch");
  const [version, setVersion] = useState(summary);
  const [reopenOpen, setReopenOpen] = useState(false);

  const reload = useCallback(async () => {
    const { data } = await browserApi.GET("/statements/{versionId}", { params: { path: { versionId: summary.id } } });
    if (data) setVersion(data);
    return data;
  }, [summary.id]);

  // The worker renders the PDFs and sends the mails; look again until it is done.
  const pending = !version.documentsReady || version.tenants.some((x) => x.delivery?.status === "QUEUED");
  useEffect(() => {
    if (!pending) return;
    const timer = setInterval(() => void reload(), 1500);
    return () => clearInterval(timer);
  }, [pending, reload]);

  async function reopen() {
    const { error } = await browserApi.POST("/periods/{periodId}/reopen", {
      params: { path: { periodId: version.periodId } },
    });
    if (!error) await onReopened();
  }

  return (
    <section aria-labelledby="version-title" className="flex flex-col gap-6" data-testid="version">
      <div>
        <h2 id="version-title" className="text-xl font-semibold">
          {t("versionLabel", { number: version.number, kind: version.kind, date: dateTime(version.finalisedAt) })}
        </h2>
        <p className="text-sm break-all text-slate-700">{t("hash", { hash: version.contentHash })}</p>
      </div>
      <Documents version={version} />
      {owner && <NextYear periodId={version.periodId} />}
      <div className="flex flex-col gap-3">
        <h3 className="text-lg font-semibold">{t("deliveryTitle")}</h3>
        <p className="max-w-prose text-slate-800">{t("deliveryHelp")}</p>
        <ul className="space-y-3">
          {version.tenants.map((tenant) => (
            <li key={tenant.id}>
              <TenantDelivery version={version} tenant={tenant} owner={owner} onChanged={reload} />
            </li>
          ))}
        </ul>
      </div>
      {owner && (
        <div className="flex flex-col gap-2">
          <h3 className="text-lg font-semibold">{t("correctionTitle")}</h3>
          <p className="max-w-prose text-slate-800">{t("correctionHelp")}</p>
          {reopenOpen ? (
            <div className="flex flex-wrap gap-3">
              <button
                type="button"
                className="rounded bg-brand-700 px-4 py-2 font-semibold text-white"
                onClick={() => void reopen()}
              >
                {t("correctionConfirm")}
              </button>
              <button
                type="button"
                className="rounded border border-slate-500 px-4 py-2"
                onClick={() => setReopenOpen(false)}
              >
                {t("cancel")}
              </button>
            </div>
          ) : (
            <div>
              <button
                type="button"
                className="rounded border border-slate-500 px-4 py-2"
                onClick={() => setReopenOpen(true)}
              >
                {t("correction")}
              </button>
            </div>
          )}
        </div>
      )}
    </section>
  );
}

function Documents({ version }: { version: StatementVersion }) {
  const t = useTranslations("Dispatch");
  if (!version.documentsReady) {
    return (
      <p role="status" data-testid="documents-pending">
        {t("documentsPending")}
      </p>
    );
  }
  const name = (tenantStatementId?: string) =>
    version.tenants.find((x) => x.id === tenantStatementId)?.tenantNames.join(", ");
  return (
    <ul className="space-y-1" data-testid="documents">
      {version.documents.map((d) => (
        <li key={d.id}>
          <a className="text-brand-700 underline" href={`/api/v1/statements/${version.id}/documents/${d.id}`}>
            {t(`document.${d.kind}`, { name: name(d.tenantStatementId) ?? "" })}
          </a>
        </li>
      ))}
    </ul>
  );
}

function TenantDelivery({
  version,
  tenant,
  owner,
  onChanged,
}: {
  version: StatementVersion;
  tenant: TenantStatementInfo;
  owner: boolean;
  onChanged: () => Promise<unknown>;
}) {
  const t = useTranslations("Dispatch");
  const today = useMemo(() => new Date().toLocaleDateString("sv-SE", { timeZone: "Europe/Berlin" }), []);
  const [channel, setChannel] = useState<"POST" | "HAND">("POST");
  const [day, setDay] = useState(today);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const balance = cents(tenant.balance);
  const prefix = `delivery-${tenant.id}`;

  async function deliver(body: { channel: "EMAIL" | "POST" | "HAND"; deliveredOn?: string }) {
    setBusy(true);
    setError(null);
    const { error: problem } = await browserApi.POST("/statements/{versionId}/deliveries", {
      params: { path: { versionId: version.id }, header: { "Idempotency-Key": idempotencyKey() } },
      body: { tenantStatementId: tenant.id, ...body },
    });
    setBusy(false);
    if (problem) return setError(t(`deliveryError.${knownDeliveryError(problemCode(problem))}`));
    await onChanged();
  }

  return (
    <fieldset className="space-y-3 rounded border border-slate-300 p-4" data-testid="tenant-delivery">
      <legend className="px-1 font-semibold">
        {tenant.unitName} · {tenant.tenantNames.join(", ")}
      </legend>
      <p>
        {balance > BigInt(0)
          ? t("backPayment", { amount: euroOf(tenant.balance) })
          : t("refund", { amount: euro(-balance) })}
      </p>
      {version.documentsReady && (
        <p>
          <a
            className="text-brand-700 underline"
            href={`/api/v1/statements/${version.id}/tenants/${tenant.id}/receipts`}
            data-testid="receipt-pack"
          >
            {t("receiptPack")}
          </a>
        </p>
      )}
      <p role="status" data-testid="delivery-status">
        {tenant.delivery
          ? t(`status.${tenant.delivery.status}`, {
              channel: t(`channel.${tenant.delivery.channel}`),
              date: german(tenant.delivery.date),
            })
          : t("notDelivered")}
      </p>
      {owner && version.documentsReady && (
        <div className="flex flex-col gap-3">
          {tenant.email && (
            <div>
              <button
                type="button"
                disabled={busy}
                className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
                onClick={() => void deliver({ channel: "EMAIL" })}
              >
                {t("sendEmail", { email: tenant.email })}
              </button>
            </div>
          )}
          <div className="grid items-end gap-3 sm:grid-cols-3">
            <SelectField
              id={`${prefix}-channel`}
              label={t("manualChannel")}
              value={channel}
              onChange={(e) => setChannel(e.target.value as "POST" | "HAND")}
            >
              <option value="POST">{t("channel.POST")}</option>
              <option value="HAND">{t("channel.HAND")}</option>
            </SelectField>
            <Field
              id={`${prefix}-day`}
              type="date"
              label={t("manualDay")}
              value={day}
              max={today}
              onChange={(e) => setDay(e.target.value)}
            />
            <div>
              <button
                type="button"
                disabled={busy || !day}
                className="rounded border border-slate-500 px-4 py-2 disabled:opacity-60"
                onClick={() => void deliver({ channel, deliveredOn: day })}
              >
                {t("recordDelivery")}
              </button>
            </div>
          </div>
          <ErrorAlert message={error} />
        </div>
      )}
      {tenant.objectionUntil && <ObjectionForm tenant={tenant} owner={owner} />}
    </fieldset>
  );
}

const OUTCOMES: ObjectionOutcome[] = ["OPEN", "CORRECTED", "REJECTED", "WITHDRAWN"];

/**
 * Stage 12, BR-02: the tenant may object within 12 months of receiving the statement. The landlord
 * records objections here; they count towards the season's dispute rate. A correction itself is a new
 * statement version (below).
 */
function ObjectionForm({ tenant, owner }: { tenant: TenantStatementInfo; owner: boolean }) {
  const t = useTranslations("Dispatch");
  const existing = tenant.objection;
  const etag = useRef(`"${existing?.version ?? 0}"`);
  const [open, setOpen] = useState(!!existing);
  const [late, setLate] = useState(existing?.late ?? false);
  const [draft, setDraft] = useState<ObjectionInput>({
    receivedOn: existing?.receivedOn ?? "",
    outcome: existing?.outcome ?? "OPEN",
    note: existing?.note ?? "",
  });
  const save = useCallback(
    async (d: ObjectionInput): Promise<string | null> => {
      const { data, error } = await browserApi.PUT("/tenant-statements/{tenantStatementId}/objection", {
        params: { path: { tenantStatementId: tenant.id }, header: { "If-Match": etag.current } },
        body: { ...d, note: d.note || undefined },
      });
      if (error || !data) return problemCode(error);
      etag.current = `"${data.version}"`;
      setLate(data.late);
      return null;
    },
    [tenant.id],
  );
  const { state, flush } = useAutosave(draft, owner && open && draft.receivedOn !== "", save);
  const prefix = `objection-${tenant.id}`;
  const until = german(tenant.objectionUntil!);

  if (!open) {
    return (
      <div className="flex flex-col gap-2 border-t border-slate-200 pt-3">
        <p className="text-sm text-slate-700">{t("objectionUntil", { date: until })}</p>
        {owner && (
          <div>
            <button type="button" className="rounded border border-slate-500 px-4 py-2" onClick={() => setOpen(true)}>
              {t("objectionAdd")}
            </button>
          </div>
        )}
      </div>
    );
  }
  return (
    <fieldset
      className="grid gap-3 border-t border-slate-200 pt-3 sm:grid-cols-2"
      onBlur={flush}
      disabled={!owner}
      data-testid="objection"
    >
      <legend className="sr-only">{t("objectionTitle")}</legend>
      <h4 className="font-semibold sm:col-span-2" aria-hidden="true">
        {t("objectionTitle")}
      </h4>
      <p className="text-sm text-slate-700 sm:col-span-2">{t("objectionUntil", { date: until })}</p>
      <Field
        id={`${prefix}-received`}
        type="date"
        label={t("objectionReceived")}
        value={draft.receivedOn}
        onChange={(e) => setDraft((d) => ({ ...d, receivedOn: e.target.value }))}
      />
      <SelectField
        id={`${prefix}-outcome`}
        label={t("objectionOutcome")}
        value={draft.outcome}
        onChange={(e) => setDraft((d) => ({ ...d, outcome: e.target.value as ObjectionOutcome }))}
      >
        {OUTCOMES.map((o) => (
          <option key={o} value={o}>
            {t(`objectionOutcomes.${o}`)}
          </option>
        ))}
      </SelectField>
      <div className="space-y-1 sm:col-span-2">
        <label htmlFor={`${prefix}-note`} className="block font-medium">
          {t("objectionNote")}
        </label>
        <textarea
          id={`${prefix}-note`}
          rows={3}
          maxLength={2000}
          className="block w-full rounded border border-slate-500 px-3 py-2 disabled:bg-slate-100"
          value={draft.note ?? ""}
          onChange={(e) => setDraft((d) => ({ ...d, note: e.target.value }))}
        />
      </div>
      {late && (
        <p className="rounded border border-amber-600 bg-amber-50 px-4 py-3 sm:col-span-2" data-testid="objection-late">
          {t("objectionLate")}
        </p>
      )}
      <div className="sm:col-span-2">
        <SaveStatus state={state} id={`${prefix}-save`} />
      </div>
    </fieldset>
  );
}

const DELIVERY_ERRORS = [
  "TENANT_EMAIL_MISSING",
  "DOCUMENTS_NOT_READY",
  "DELIVERY_DATE_INVALID",
  "DELIVERY_DATE_REQUIRED",
  "STATEMENT_SUPERSEDED",
  "MAIL_LIMIT_REACHED",
  "FORBIDDEN",
];
function knownDeliveryError(code: string) {
  return DELIVERY_ERRORS.includes(code) ? code : "generic";
}
