/**
 * The path to go to after sign-in, only if it stays on this site. Browsers read `\` as `/` and drop tabs
 * and line breaks, so `/\evil.example` or `/<TAB>/evil.example` would leave the site like `//evil.example`;
 * those, and anything not starting with a single `/`, give [fallback] (security review, Dec 2026).
 */
export function safeNext(next: string | undefined, fallback = "/abrechnung"): string {
  if (!next || !/^\/[^/\\]/.test(next) || /[\\\u0000-\u001f\u007f]/.test(next)) return fallback;
  return next;
}
