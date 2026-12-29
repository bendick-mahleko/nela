import { getTranslations } from "next-intl/server";
import { requireSession } from "@/lib/requireSession";
import { Closure, DataExport } from "./DataAndClosure";
import { AccountSwitch } from "./AccountSwitch";
import { ErikaLinkSection } from "./ErikaLink";
import { Helpers } from "./Helpers";
import { TwoFactor } from "./TwoFactor";

export default async function AccountPage() {
  const session = await requireSession("/konto");
  const t = await getTranslations("Account");
  return (
    <div className="flex max-w-2xl flex-col gap-8">
      <h1 className="text-2xl font-semibold">
        {t("title")}: {session.account?.name}
      </h1>
      {(session.accounts?.length ?? 0) > 1 && (
        <AccountSwitch accounts={session.accounts ?? []} currentId={session.account?.id ?? ""} />
      )}
      <TwoFactor enabled={session.user?.totpEnabled ?? false} />
      {session.role === "OWNER" ? (
        <Helpers />
      ) : (
        <p>{t(session.role === "TAX_ADVISOR" ? "taxAdvisorNote" : "helperNote")}</p>
      )}
      {session.role === "OWNER" && <ErikaLinkSection />}
      {session.role === "OWNER" && <DataExport />}
      {session.role === "OWNER" && <Closure accountName={session.account?.name ?? ""} />}
    </div>
  );
}
