import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { notFound, redirect } from "next/navigation";
import { CostsStep } from "@/components/wizard/CostsStep";
import { DeadlineBanner } from "@/components/wizard/DeadlineBanner";
import { DispatchStep } from "@/components/wizard/DispatchStep";
import { DistributionStep } from "@/components/wizard/DistributionStep";
import { PropertyStep } from "@/components/wizard/PropertyStep";
import { ReviewStep } from "@/components/wizard/ReviewStep";
import { TenanciesStep } from "@/components/wizard/TenanciesStep";
import { WizardSteps } from "@/components/wizard/WizardSteps";
import { stepIndex, wizardSteps } from "@/components/wizard/steps";
import { requireSession } from "@/lib/requireSession";

/**
 * One step of the statement wizard, behind sign-in. "objekt" and "mieter" have their forms
 * (Stage 4), "kosten" since Stage 5, "verteilung" and "pruefen" since Stage 6, "versand" since
 * Stage 7.
 */
export default async function WizardStepPage({ params }: { params: Promise<{ schritt: string }> }) {
  const { schritt } = await params;
  const index = stepIndex(schritt);
  const step = wizardSteps[index];
  if (!step) notFound();
  const session = await requireSession(`/abrechnung/${step.slug}`);
  if (session.role === "TAX_ADVISOR") redirect("/unterlagen");

  const t = await getTranslations("Wizard");
  const previous = wizardSteps[index - 1];
  const next = wizardSteps[index + 1];

  return (
    <div className="flex flex-col gap-8">
      <WizardSteps current={step.slug} />
      <DeadlineBanner />

      <section aria-labelledby="step-title" className="flex flex-col gap-3">
        <p className="text-sm text-slate-700">{t("stepOf", { current: index + 1, total: wizardSteps.length })}</p>
        <h1 id="step-title" className="text-2xl font-semibold">
          {t(`steps.${step.slug}.title`)}
        </h1>
        <p className="max-w-prose text-slate-800">{t(`steps.${step.slug}.help`)}</p>
        {step.slug === "objekt" ? (
          <PropertyStep />
        ) : step.slug === "mieter" ? (
          <TenanciesStep />
        ) : step.slug === "kosten" ? (
          <CostsStep />
        ) : step.slug === "verteilung" ? (
          <DistributionStep />
        ) : step.slug === "pruefen" ? (
          <ReviewStep />
        ) : (
          <DispatchStep />
        )}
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
