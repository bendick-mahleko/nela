import { getTranslations } from "next-intl/server";
import { requireSession } from "@/lib/requireSession";
import { SupportForm } from "./SupportForm";

/** Stage 12: questions and problems reach NELA's support mailbox. */
export default async function HelpPage() {
  await requireSession("/hilfe");
  const t = await getTranslations("Support");
  return (
    <div className="flex max-w-2xl flex-col gap-6">
      <h1 className="text-2xl font-semibold">{t("title")}</h1>
      <p>{t("intro")}</p>
      <p className="text-slate-800">{t("noLegalAdvice")}</p>
      <SupportForm />
    </div>
  );
}
