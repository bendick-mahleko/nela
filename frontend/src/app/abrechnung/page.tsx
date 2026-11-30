import { redirect } from "next/navigation";
import { wizardSteps } from "@/components/wizard/steps";

/** /abrechnung opens the first step. From Stage 4 it resumes where the landlord stopped (NF-03). */
export default function WizardStart() {
  redirect(`/abrechnung/${wizardSteps[0].slug}`);
}
