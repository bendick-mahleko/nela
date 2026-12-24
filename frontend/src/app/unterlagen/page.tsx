import { getTranslations } from "next-intl/server";
import { requireSession } from "@/lib/requireSession";
import { Documents } from "./Documents";

/** Release 2: the tax advisor's read-only view of statements and cost lists (also open to owner and helpers). */
export default async function DocumentsPage() {
  const session = await requireSession("/unterlagen");
  const t = await getTranslations("Documents");
  return (
    <div className="flex flex-col gap-6">
      <h1 className="text-2xl font-semibold">{t("title", { account: session.account?.name ?? "" })}</h1>
      <p className="max-w-prose">{t("intro")}</p>
      <Documents />
    </div>
  );
}
