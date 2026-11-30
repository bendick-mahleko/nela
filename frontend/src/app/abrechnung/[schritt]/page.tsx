import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { notFound } from "next/navigation";
import { WizardSteps } from "@/components/wizard/WizardSteps";
import { stepIndex, wizardSteps } from "@/components/wizard/steps";

/**
 * One step of the statement wizard. Stage 1 is the shell: navigation, heading, help text and
 * back/next. The forms arrive with the stages named in steps.ts.
 */
export default async function WizardStepPage({ params }: { params: Promise<{ schritt: string }> }) {
  const { schritt } = await params;
  const index = stepIndex(schritt);
  const step = wizardSteps[index];
  if (!step) notFound();

  const t = await getTranslations("Wizard");
  const previous = wizardSteps[index - 1];
  const next = wizardSteps[index + 1];

  return (
    <div className="flex flex-col gap-8">
      <WizardSteps current={step.slug} />

      <section aria-labelledby="step-title" className="flex flex-col gap-3">
        <p className="text-sm text-slate-700">{t("stepOf", { current: index + 1, total: wizardSteps.length })}</p>
        <h1 id="step-title" className="text-2xl font-semibold">
          {t(`steps.${step.slug}.title`)}
        </h1>
        <p className="max-w-prose text-slate-800">{t(`steps.${step.slug}.help`)}</p>
        <div className="rounded border border-dashed border-slate-400 bg-slate-50 px-4 py-6 text-slate-800">
          <p>{t("comingSoon")}</p>
          <p className="text-sm text-slate-700">{t("plannedIn", { stage: step.stage })}</p>
        </div>
      </section>

      <div className="flex flex-wrap justify-between gap-3">
        {previous ? (
          <Link
            href={`/abrechnung/${previous.slug}`}
            className="rounded border border-slate-500 px-4 py-2 text-slate-900 hover:bg-slate-100"
          >
            {t("back")}
          </Link>
        ) : (
          <span />
        )}
        {next && (
          <Link
            href={`/abrechnung/${next.slug}`}
            className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900"
          >
            {t("next")}
          </Link>
        )}
      </div>
    </div>
  );
}
