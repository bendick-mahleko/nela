import { getTranslations } from "next-intl/server";

export default async function TermsPage() {
  const t = await getTranslations("Legal");
  return (
    <article className="max-w-prose space-y-4">
      <h1 className="text-2xl font-semibold">{t("termsTitle")}</h1>
      <p className="rounded border border-amber-700 bg-amber-50 px-4 py-3 text-amber-900">{t("draft")}</p>
      <p>{t("termsBody")}</p>
    </article>
  );
}
