import { redirect } from "next/navigation";
import { wizardSteps } from "@/components/wizard/steps";
import { requireSession } from "@/lib/requireSession";

/** /abrechnung opens the first step. From Stage 4 it resumes where the landlord stopped (NF-03). */
export default async function WizardStart() {
  const session = await requireSession("/abrechnung");
  // The tax advisor only reads (Release 2): statements and cost lists are on their own page.
  if (session.role === "TAX_ADVISOR") redirect("/unterlagen");
  redirect(`/abrechnung/${wizardSteps[0].slug}`);
}
