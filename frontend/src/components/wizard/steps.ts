/**
 * The steps of the annual statement wizard, in the order of the core process
 * (requirements §3): property → tenancies → costs → keys/heating/CO2 → draft → final PDF.
 * `stage` is the build-plan stage that fills the step with its real form.
 */
export const wizardSteps = [
  { slug: "objekt", stage: 4 },
  { slug: "mieter", stage: 4 },
  { slug: "kosten", stage: 5 },
  { slug: "verteilung", stage: 6 },
  { slug: "pruefen", stage: 6 },
  { slug: "versand", stage: 7 },
] as const;

export type WizardStep = (typeof wizardSteps)[number];
export type WizardSlug = WizardStep["slug"];

export function stepIndex(slug: string): number {
  return wizardSteps.findIndex((s) => s.slug === slug);
}
