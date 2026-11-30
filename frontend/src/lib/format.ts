/**
 * Exact money and date formatting for the wizard. Amounts travel as decimal strings ("1234.50",
 * possibly negative); they are converted to cents as BigInt, never to floating point.
 */

/** "1234.50" or "-532.8" → cents, exact. */
export function cents(api: string): bigint {
  const negative = api.startsWith("-");
  const [whole = "0", fraction = ""] = (negative ? api.slice(1) : api).split(".");
  const value = BigInt(whole || "0") * BigInt(100) + BigInt((fraction + "00").slice(0, 2));
  return negative ? -value : value;
}

/** Cents → "1.234,50 €". */
export function euro(value: bigint): string {
  const negative = value < BigInt(0);
  const abs = negative ? -value : value;
  const whole = (abs / BigInt(100)).toString().replace(/\B(?=(\d{3})+(?!\d))/g, ".");
  const fraction = (abs % BigInt(100)).toString().padStart(2, "0");
  return `${negative ? "-" : ""}${whole},${fraction} €`;
}

/** "1234.50" → "1.234,50 €". */
export function euroOf(api: string): string {
  return euro(cents(api));
}

/** "72.5" → "72,5" (key values and other plain numbers). */
export function number(api: string): string {
  const [whole = "0", fraction] = api.split(".");
  const grouped = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ".");
  return fraction ? `${grouped},${fraction}` : grouped;
}

/** "2027-12-31" → "31.12.2027". */
export function german(iso: string): string {
  const [y, m, d] = iso.split("-");
  return `${d}.${m}.${y}`;
}
