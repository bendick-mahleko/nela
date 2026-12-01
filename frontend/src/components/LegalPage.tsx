import { getTranslations } from "next-intl/server";

type Section = { title: string; paragraphs: string[] };

/** A legal page (terms, privacy notice, imprint) from de.json, marked as a draft until the lawyer has reviewed it. */
export async function LegalPage({ titleKey, sectionsKey }: { titleKey: string; sectionsKey: string }) {
  const t = await getTranslations("Legal");
  const sections = t.raw(sectionsKey) as Section[];
  return (
    <article className="max-w-prose space-y-6">
      <h1 className="text-2xl font-semibold">{t(titleKey)}</h1>
      <p className="rounded border border-amber-700 bg-amber-50 px-4 py-3 text-amber-900">{t("draft")}</p>
      <p className="text-sm text-slate-700">{t("asOf")}</p>
      {sections.map((s) => (
        <section key={s.title} className="space-y-2">
          <h2 className="text-lg font-semibold">{s.title}</h2>
          {s.paragraphs.map((p) => (
            <p key={p}>{p}</p>
          ))}
        </section>
      ))}
    </article>
  );
}
