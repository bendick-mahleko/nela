import "server-only";
import { cache } from "react";
import createClient from "openapi-fetch";
import type { components, paths } from "./schema";

/**
 * Typed client for the NELA API, generated from api/openapi.yaml (`pnpm gen:api`).
 *
 * Server-side only: server components call nela-api over the internal network
 * (NELA_API_INTERNAL_URL). Browser calls go through the same origin: /api/v1 is forwarded by
 * src/proxy.ts locally and by Caddy in staging and production.
 */
const baseUrl = `${process.env.NELA_API_INTERNAL_URL ?? "http://localhost:8180"}/api/v1`;

export const api = createClient<paths>({ baseUrl });

export type Health = components["schemas"]["Health"];
export type HealthStatus = components["schemas"]["HealthStatus"];
export type Session = components["schemas"]["Session"];

/** Fetches /health. Returns null if the API can't be reached at all. */
export async function fetchHealth(): Promise<Health | null> {
  try {
    const { data, error, response } = await api.GET("/health", {
      cache: "no-store",
      signal: AbortSignal.timeout(5000),
    });
    // 503 still carries a Health body describing what is down.
    if (data) return data;
    if (response.status === 503 && error) return error as unknown as Health;
    return null;
  } catch {
    return null;
  }
}

/** The browser's cookies, forwarded so the API sees the user's session (server components only). */
async function sessionHeaders(): Promise<HeadersInit> {
  const { cookies } = await import("next/headers");
  const cookie = (await cookies()).toString();
  return cookie ? { cookie } : {};
}

/** Sign-in state of the current browser; ANONYMOUS if the API can't be reached. Cached per request. */
export const fetchSession = cache(async (): Promise<Session> => {
  try {
    const { data } = await api.GET("/auth/session", {
      headers: await sessionHeaders(),
      cache: "no-store",
      signal: AbortSignal.timeout(5000),
    });
    return data ?? { state: "ANONYMOUS" };
  } catch {
    return { state: "ANONYMOUS" };
  }
});
