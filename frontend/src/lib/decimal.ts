/**
 * Money and areas travel as decimal strings ("1234.50", Software Design §7); landlords type German
 * numbers ("1.234,50"). These helpers convert between both without floating point.
 */

/** "1.234,50" or "1234.5" → "1234.50"-style API string, or null if it isn't a valid non-negative number. */
export function toApiDecimal(input: string, places = 2): string | null {
  const text = input.trim().replace(/\s/g, "");
  if (text === "") return null;
  const normalised = text.includes(",") ? text.replace(/\./g, "").replace(",", ".") : text;
  const pattern = new RegExp(`^[0-9]{1,9}(\\.[0-9]{1,${places}})?$`);
  return pattern.test(normalised) ? normalised : null;
}

/** Like [toApiDecimal], but a leading minus is allowed (balances: negative = refund). */
export function toSignedApiDecimal(input: string, places = 2): string | null {
  const text = input
    .trim()
    .replace(/\s/g, "")
    .replace(/^\u2212/, "-");
  const negative = text.startsWith("-");
  const value = toApiDecimal(negative ? text.slice(1) : text, places);
  return value === null ? null : negative && value !== "0" ? `-${value}` : value;
}

/** "1234.50" → "1234,50" for display in an input. */
export function toGermanDecimal(api: string | undefined | null): string {
  return api ? api.replace(".", ",") : "";
}
