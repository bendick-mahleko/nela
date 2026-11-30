import { NextResponse, type NextRequest } from "next/server";

/**
 * Content Security Policy with a fresh nonce per request (as in ERIKA). Next.js reads the nonce
 * from the request's CSP header and puts it on its own scripts. `NELA_CSP_CONNECT_SRC` adds
 * origins the browser talks to directly (the object store for receipt uploads, Stage 5).
 */
function contentSecurityPolicy(nonce: string): string {
  const dev = process.env.NODE_ENV === "development";
  // `pnpm dev` runs against the local SeaweedFS (infra/local, port 9100) unless told otherwise.
  const extra = process.env.NELA_CSP_CONNECT_SRC ?? (dev ? "http://localhost:9100" : "");
  const connect = ["'self'", ...extra.split(/\s+/).filter(Boolean)];
  return [
    "default-src 'self'",
    `script-src 'self' 'nonce-${nonce}' 'strict-dynamic'${dev ? " 'unsafe-eval'" : ""}`,
    // Next.js and React set a few inline style attributes; no external styles are loaded.
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: blob:",
    "font-src 'self'",
    `connect-src ${connect.join(" ")}`,
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'",
  ].join("; ");
}

/**
 * - `/api/v1/*`: forwarded to nela-api, so session and CSRF cookies (Stage 4) are first-party for
 *   the web app's origin. Read at runtime, so one image fits every environment. In staging and
 *   production Caddy routes /api/* to nela-api directly.
 * - pages: the CSP header above.
 */
export function proxy(request: NextRequest) {
  if (request.nextUrl.pathname.startsWith("/api/v1/")) {
    const apiBase = process.env.NELA_API_INTERNAL_URL ?? "http://localhost:8180";
    const target = new URL(request.nextUrl.pathname + request.nextUrl.search, apiBase);
    return NextResponse.rewrite(target);
  }
  const nonce = Buffer.from(crypto.randomUUID()).toString("base64");
  const csp = contentSecurityPolicy(nonce);
  const headers = new Headers(request.headers);
  headers.set("x-nonce", nonce);
  headers.set("Content-Security-Policy", csp);
  const response = NextResponse.next({ request: { headers } });
  response.headers.set("Content-Security-Policy", csp);
  return response;
}

export const config = {
  matcher: [
    "/api/v1/:path*",
    // Pages; not static assets or prefetches.
    {
      source: "/((?!_next/static|_next/image|favicon.ico|icon.svg).*)",
      missing: [
        { type: "header", key: "next-router-prefetch" },
        { type: "header", key: "purpose", value: "prefetch" },
      ],
    },
  ],
};
