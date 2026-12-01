import { getTranslations } from "next-intl/server";
import { requireSession } from "@/lib/requireSession";
import { FeedbackForm } from "./FeedbackForm";

/** Beta feedback (Stage 11), with the price and trace-appendix questions. */
export default async function FeedbackPage() {
  await requireSession("/feedback");
  const t = await getTranslations("Beta");
  return (
    <div className="flex max-w-2xl flex-col gap-6">
      <h1 className="text-2xl font-semibold">{t("feedbackTitle")}</h1>
      <p>{t("feedbackIntro")}</p>
      <FeedbackForm />
    </div>
  );
}
