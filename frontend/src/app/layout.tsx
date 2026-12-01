import type { Metadata } from "next";
import { NextIntlClientProvider } from "next-intl";
import { getLocale, getTranslations } from "next-intl/server";
import Link from "next/link";
import { UserMenu } from "@/components/UserMenu";
import "./globals.css";

// Every page is rendered per request, so each response gets its own CSP nonce (src/proxy.ts);
// prerendered HTML would carry no nonce and the browser would block its scripts.
export const dynamic = "force-dynamic";

export async function generateMetadata(): Promise<Metadata> {
  const t = await getTranslations("Layout");
  return { title: t("productName"), description: t("productTagline") };
}

export default async function RootLayout({ children }: { children: React.ReactNode }) {
  const locale = await getLocale();
  const t = await getTranslations("Layout");
  const tf = await getTranslations("Footer");
  return (
    <html lang={locale}>
      <body className="flex min-h-screen flex-col">
        <a
          href="#main"
          className="sr-only focus:not-sr-only focus:absolute focus:left-4 focus:top-4 focus:rounded focus:bg-white focus:px-4 focus:py-2 focus:shadow"
        >
          {t("skipToContent")}
        </a>
        <NextIntlClientProvider>
          <header className="border-b border-slate-200 bg-brand-900 text-white">
            <div className="mx-auto flex max-w-5xl flex-wrap items-baseline gap-x-4 gap-y-1 px-4 py-4">
              <Link href="/" className="text-xl font-semibold tracking-wide text-white">
                {t("productName")}
              </Link>
              <span className="text-sm text-slate-200">{t("productTagline")}</span>
              <UserMenu />
            </div>
          </header>
          <main id="main" className="mx-auto w-full max-w-5xl flex-1 px-4 py-8">
            {children}
          </main>
        </NextIntlClientProvider>
        <footer className="border-t border-slate-200 bg-slate-50 text-sm text-slate-700">
          <nav
            aria-label={tf("label")}
            className="mx-auto flex max-w-5xl flex-wrap items-center gap-x-5 gap-y-2 px-4 py-4"
          >
            <p>{tf("noLegalAdvice")}</p>
            <Link href="/nutzungsbedingungen" className="underline-offset-4 hover:underline">
              {tf("terms")}
            </Link>
            <Link href="/auftragsverarbeitung" className="underline-offset-4 hover:underline">
              {tf("dpa")}
            </Link>
            <Link href="/datenschutz" className="underline-offset-4 hover:underline">
              {tf("privacy")}
            </Link>
            <Link href="/impressum" className="underline-offset-4 hover:underline">
              {tf("imprint")}
            </Link>
            <Link href="/hilfe" className="underline-offset-4 hover:underline">
              {tf("help")}
            </Link>
          </nav>
        </footer>
      </body>
    </html>
  );
}
