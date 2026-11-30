import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { wizardSteps, type WizardSlug } from "./steps";

/**
 * Step navigation of the wizard (NF-02). An ordered list of links, so screen readers announce
 * "list, 6 items" and the position; the current step carries aria-current="step" (WCAG 2.1 AA).
 * Every step stays reachable: once-a-year users stop and resume anywhere (NF-03).
 */
export async function WizardSteps({ current }: { current: WizardSlug }) {
  const t = await getTranslations("Wizard");
  return (
    <nav aria-label={t("label")}>
      <ol className="flex flex-col gap-1 sm:flex-row sm:flex-wrap sm:gap-2">
        {wizardSteps.map((step, i) => {
          const active = step.slug === current;
          return (
            <li key={step.slug}>
              <Link
                href={`/abrechnung/${step.slug}`}
                aria-current={active ? "step" : undefined}
                className={
                  "flex items-center gap-2 rounded px-3 py-2 text-sm " +
                  (active
                    ? "bg-brand-700 font-semibold text-white"
                    : "text-slate-800 underline-offset-4 hover:bg-brand-50 hover:underline")
                }
              >
                <span
                  aria-hidden="true"
                  className={
                    "flex h-6 w-6 shrink-0 items-center justify-center rounded-full border text-xs " +
                    (active ? "border-white" : "border-slate-500")
                  }
                >
                  {i + 1}
                </span>
                {t(`steps.${step.slug}.title`)}
                {active && <span className="sr-only">({t("current")})</span>}
              </Link>
            </li>
          );
        })}
      </ol>
    </nav>
  );
}
