import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { HealthPanel } from "@/components/HealthPanel";

export default async function Home() {
  const t = await getTranslations("Home");
  return (
    <div className="flex flex-col gap-8">
      <section className="flex flex-col gap-4">
        <h1 className="text-3xl font-semibold">{t("title")}</h1>
        <p className="max-w-prose text-lg text-slate-800">{t("intro")}</p>
        <p>
          <Link
            href="/abrechnung"
            className="inline-block rounded bg-brand-700 px-5 py-3 font-semibold text-white hover:bg-brand-900"
          >
            {t("start")}
          </Link>
        </p>
        <p className="max-w-prose text-sm text-slate-700">{t("preview")}</p>
      </section>
      <HealthPanel />
    </div>
  );
}
