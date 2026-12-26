"use client";

import { useTranslations } from "next-intl";
import type { InputHTMLAttributes, ReactNode, SelectHTMLAttributes, TextareaHTMLAttributes } from "react";
import type { SaveState } from "@/lib/useAutosave";

/** Labelled input with a plain-language hint announced with the field (NF-02, WCAG 1.3.1, 3.3.2). */
export function Field({
  id,
  label,
  hint,
  error,
  ...input
}: { id: string; label: string; hint?: string; error?: string | null } & InputHTMLAttributes<HTMLInputElement>) {
  const hintId = hint ? `${id}-hint` : undefined;
  const errorId = error ? `${id}-error` : undefined;
  return (
    <div className="space-y-1">
      <label htmlFor={id} className="block font-medium">
        {label}
      </label>
      <input
        id={id}
        name={id}
        aria-describedby={[hintId, errorId].filter(Boolean).join(" ") || undefined}
        aria-invalid={error ? true : undefined}
        className="block w-full rounded border border-slate-500 px-3 py-2 disabled:bg-slate-100 disabled:text-slate-700"
        {...input}
      />
      {hint && (
        <p id={hintId} className="text-sm text-slate-700">
          {hint}
        </p>
      )}
      {error && (
        <p id={errorId} className="text-sm text-red-800">
          {error}
        </p>
      )}
    </div>
  );
}

/** Like [Field], for text over several lines (e.g. a postal address, one line per address line). */
export function TextAreaField({
  id,
  label,
  hint,
  error,
  ...textarea
}: { id: string; label: string; hint?: string; error?: string | null } & TextareaHTMLAttributes<HTMLTextAreaElement>) {
  const hintId = hint ? `${id}-hint` : undefined;
  const errorId = error ? `${id}-error` : undefined;
  return (
    <div className="space-y-1">
      <label htmlFor={id} className="block font-medium">
        {label}
      </label>
      <textarea
        id={id}
        name={id}
        rows={3}
        aria-describedby={[hintId, errorId].filter(Boolean).join(" ") || undefined}
        aria-invalid={error ? true : undefined}
        className="block w-full rounded border border-slate-500 px-3 py-2 disabled:bg-slate-100 disabled:text-slate-700"
        {...textarea}
      />
      {hint && (
        <p id={hintId} className="text-sm text-slate-700">
          {hint}
        </p>
      )}
      {error && (
        <p id={errorId} className="text-sm text-red-800">
          {error}
        </p>
      )}
    </div>
  );
}

export function SelectField({
  id,
  label,
  hint,
  children,
  ...select
}: { id: string; label: string; hint?: string; children: ReactNode } & SelectHTMLAttributes<HTMLSelectElement>) {
  const hintId = hint ? `${id}-hint` : undefined;
  return (
    <div className="space-y-1">
      <label htmlFor={id} className="block font-medium">
        {label}
      </label>
      <select
        id={id}
        name={id}
        aria-describedby={hintId}
        className="block w-full rounded border border-slate-500 bg-white px-3 py-2"
        {...select}
      >
        {children}
      </select>
      {hint && (
        <p id={hintId} className="text-sm text-slate-700">
          {hint}
        </p>
      )}
    </div>
  );
}

export function ErrorAlert({ message }: { message: string | null }) {
  // Always rendered so screen readers announce changes to the live region.
  return (
    <div
      role="alert"
      aria-live="assertive"
      className={message ? "rounded border border-red-700 bg-red-50 px-4 py-3 text-red-900" : ""}
    >
      {message}
    </div>
  );
}

export function SubmitButton({ busy, children }: { busy: boolean; children: ReactNode }) {
  return (
    <button
      type="submit"
      disabled={busy}
      aria-busy={busy}
      className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
    >
      {children}
    </button>
  );
}

export function AuthCard({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section aria-labelledby="auth-title" className="mx-auto max-w-md rounded-lg border border-slate-200 p-6 shadow-sm">
      <h1 id="auth-title" className="mb-4 text-2xl font-semibold">
        {title}
      </h1>
      {children}
    </section>
  );
}

/** Autosave status, announced politely (NF-03). */
export function SaveStatus({ state, id }: { state: SaveState; id?: string }) {
  const t = useTranslations("Save");
  const text =
    state.kind === "saving"
      ? t("saving")
      : state.kind === "saved"
        ? t("saved")
        : state.kind === "error"
          ? t(`error.${knownError(state.code)}`)
          : "";
  return (
    <p
      id={id}
      role="status"
      aria-live="polite"
      data-save-state={state.kind}
      className={state.kind === "error" ? "text-sm text-red-800" : "text-sm text-slate-700"}
    >
      {text}
    </p>
  );
}

const SAVE_ERRORS = [
  "VERSION_CONFLICT",
  "OBJECTION_DATE_INVALID",
  "HEATING_SPLIT_PERCENT_INVALID",
  "KEY_METER_TYPE_REQUIRED",
  "METER_READING_INVALID",
  "HEATING_SPLIT_NOT_AVAILABLE",
  "TENANCY_OVERLAP",
  "VALIDATION_FAILED",
  "TENANCY_ENDS_BEFORE_START",
  "UNAUTHORIZED",
  "COST_PASSABLE_EXCEEDS_AMOUNT",
  "COST_LABOUR_EXCEEDS_PASSABLE",
  "COST_LABOUR_TYPE_REQUIRED",
  "COST_OUTSIDE_PERIOD",
  "COST_BILLING_PERIOD_INVALID",
  "PERIOD_NOT_DRAFT",
  "RECEIPT_NOT_FOUND",
  "KEY_VALUES_REQUIRED",
  "KEY_NAME_REQUIRED",
  "CO2_FIGURES_INCOMPLETE",
  "SURCHARGE_OUT_OF_RANGE",
  "HEATING_UNKNOWN_UNIT",
  "HEATING_UNKNOWN_TENANCY",
  "HEATING_DUPLICATE_LINE",
  "IBAN_INVALID",
  "FORBIDDEN",
];

function knownError(code: string): string {
  return SAVE_ERRORS.includes(code) ? code : "generic";
}
