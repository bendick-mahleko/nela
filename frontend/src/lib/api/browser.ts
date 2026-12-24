import createClient, { type Middleware } from "openapi-fetch";
import type { components, paths } from "./schema";

/**
 * Typed client for calls from the browser (client components). Same origin: /api/v1 is forwarded to
 * nela-api (src/proxy.ts locally, Caddy in staging and production), so the session cookie stays
 * first-party. State-changing requests carry the CSRF token: the back end sets the `XSRF-TOKEN`
 * cookie, we echo it in the `X-XSRF-TOKEN` header (as in ERIKA).
 */
export type Problem = components["schemas"]["Problem"];
export type Session = components["schemas"]["Session"];
export type Property = components["schemas"]["Property"];
export type PropertyInput = components["schemas"]["PropertyInput"];
export type RentalUnit = components["schemas"]["RentalUnit"];
export type RentalUnitInput = components["schemas"]["RentalUnitInput"];
export type Tenancy = components["schemas"]["Tenancy"];
export type TenancyInput = components["schemas"]["TenancyInput"];
export type Prepayment = components["schemas"]["Prepayment"];
export type CostCategory = components["schemas"]["CostCategory"];
export type Member = components["schemas"]["Member"];
export type Invitation = components["schemas"]["Invitation"];
export type Period = components["schemas"]["Period"];
export type Cost = components["schemas"]["Cost"];
export type CostInput = components["schemas"]["CostInput"];
export type CostCategoryInfo = components["schemas"]["CostCategoryInfo"];
export type KeyType = components["schemas"]["KeyType"];
export type LabourType = components["schemas"]["LabourType"];
export type Receipt = components["schemas"]["Receipt"];
export type ReceiptPrefill = components["schemas"]["ReceiptPrefill"];
export type ConsumerInfo = components["schemas"]["ConsumerInfo"];
export type HeatingResults = components["schemas"]["HeatingResults"];
export type Calculation = components["schemas"]["Calculation"];
export type CalculationStatement = components["schemas"]["CalculationStatement"];
export type CalculationWarning = components["schemas"]["CalculationWarning"];
export type Traced = components["schemas"]["Traced"];
export type StatementSettings = components["schemas"]["StatementSettings"];
export type StatementSettingsView = components["schemas"]["StatementSettingsView"];
export type StatementVersion = components["schemas"]["StatementVersion"];
export type TenantStatementInfo = components["schemas"]["TenantStatementInfo"];
export type Objection = components["schemas"]["Objection"];
export type ObjectionInput = components["schemas"]["ObjectionInput"];
export type ObjectionOutcome = components["schemas"]["ObjectionOutcome"];
export type SupportTopic = components["schemas"]["SupportTopic"];
export type Meter = components["schemas"]["Meter"];
export type MeterType = components["schemas"]["MeterType"];
export type MeterReadingSheetEntry = components["schemas"]["MeterReadingSheetEntry"];
export type RequiredReading = components["schemas"]["RequiredReading"];
export type HeatingCostSplit = components["schemas"]["HeatingCostSplit"];
export type HotWaterMethod = components["schemas"]["HotWaterMethod"];
export type FuelUnit = components["schemas"]["FuelUnit"];
export type MasterDataImport = components["schemas"]["MasterDataImport"];
export type Role = components["schemas"]["Role"];
export type BillingState = components["schemas"]["BillingState"];
export type Account = components["schemas"]["Account"];
export type AccountExport = components["schemas"]["AccountExport"];
export type ErikaLink = components["schemas"]["ErikaLink"];
export type ComparisonRow = components["schemas"]["ComparisonRow"];
export type ComparisonInput = components["schemas"]["ComparisonInput"];

function readCookie(name: string): string | undefined {
  return document.cookie
    .split("; ")
    .find((c) => c.startsWith(`${name}=`))
    ?.slice(name.length + 1);
}

const csrf: Middleware = {
  async onRequest({ request }) {
    if (request.method === "GET") return request;
    let token = readCookie("XSRF-TOKEN");
    if (!token) {
      // GET /auth/session sets the cookie.
      await fetch("/api/v1/auth/session", { credentials: "same-origin" });
      token = readCookie("XSRF-TOKEN");
    }
    if (token) request.headers.set("X-XSRF-TOKEN", decodeURIComponent(token));
    return request;
  },
};

export const browserApi = createClient<paths>({ baseUrl: "/api/v1", credentials: "same-origin" });
browserApi.use(csrf);

/** Stable error code from a problem response, or "generic" if there is none. */
export function problemCode(error: unknown): string {
  if (error && typeof error === "object" && "code" in error && typeof error.code === "string") return error.code;
  return "generic";
}

/** A fresh Idempotency-Key for POST requests that create something. */
export function idempotencyKey(): string {
  return crypto.randomUUID();
}
