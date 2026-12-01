import { getTranslations } from "next-intl/server";
import { requireSession } from "@/lib/requireSession";
import { ErikaConsent } from "./ErikaConsent";

/**
 * N8 consent page: ERIKA sends the landlord here; after consent NELA hands ERIKA a one-time code
 * through the browser, and ERIKA exchanges it server to server for the link token.
 */
export default async function ErikaConsentPage({
  searchParams,
}: {
  searchParams: Promise<{ redirect_uri?: string; state?: string }>;
}) {
  const { redirect_uri: redirectUri = "", state = "" } = await searchParams;
  const query = new URLSearchParams({ redirect_uri: redirectUri, state }).toString();
  const session = await requireSession(`/verknuepfen/erika?${query}`);
  const t = await getTranslations("Erika");
  return (
    <div className="flex max-w-2xl flex-col gap-6">
      <h1 className="text-2xl font-semibold">{t("consentTitle")}</h1>
      {session.role === "OWNER" ? (
        <ErikaConsent redirectUri={redirectUri} state={state} accountName={session.account?.name ?? ""} />
      ) : (
        <p>{t("ownerOnly")}</p>
      )}
    </div>
  );
}
