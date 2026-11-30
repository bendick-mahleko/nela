import { getRequestConfig } from "next-intl/server";

/**
 * NF-11: German UI, every text in messages/de.json. Further languages can be added as files
 * next to it without touching the components.
 */
export const locales = ["de"] as const;
export type Locale = (typeof locales)[number];
export const defaultLocale: Locale = "de";

export default getRequestConfig(async () => ({
  locale: defaultLocale,
  messages: (await import(`../../messages/${defaultLocale}.json`)).default,
}));
