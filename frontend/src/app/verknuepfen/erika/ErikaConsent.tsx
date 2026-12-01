"use client";

import { useTranslations } from "next-intl";
import Link from "next/link";
import { useEffect, useState, type FormEvent } from "react";
import { ErrorAlert, SelectField, SubmitButton } from "@/components/forms";
import { browserApi, problemCode, type Property } from "@/lib/api/browser";

/** What the landlord allows: ERIKA may send supplier invoices as draft costs, nothing else. */
export function ErikaConsent({
  redirectUri,
  state,
  accountName,
}: {
  redirectUri: string;
  state: string;
  accountName: string;
}) {
  const t = useTranslations("Erika");
  const [properties, setProperties] = useState<Property[] | null>(null);
  const [property, setProperty] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let alive = true;
    browserApi.GET("/properties").then(({ data }) => {
      if (!alive) return;
      setProperties(data ?? []);
      setProperty(data?.[0]?.id ?? "");
    });
    return () => {
      alive = false;
    };
  }, []);

  async function allow(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    setError(null);
    const { data, error: problem } = await browserApi.POST("/erika-link/authorize", {
      body: { redirectUri, state, defaultPropertyId: property },
    });
    setBusy(false);
    if (problem || !data) {
      const code = problemCode(problem);
      return setError(
        t(`error.${["REDIRECT_URI_NOT_ALLOWED", "ERIKA_LINK_DISABLED"].includes(code) ? code : "generic"}`),
      );
    }
    // Back to ERIKA (an external, registered address) with the one-time code.
    window.location.assign(data.url);
  }

  if (!properties) return null;
  if (properties.length === 0) return <p>{t("noProperty")}</p>;
  return (
    <form onSubmit={allow} className="flex flex-col gap-4">
      <p>{t("consentIntro", { account: accountName })}</p>
      <ul className="list-disc pl-6">
        <li>{t("consentMay")}</li>
        <li>{t("consentMayNot")}</li>
        <li>{t("consentRevoke")}</li>
      </ul>
      <SelectField
        id="erika-property"
        label={t("defaultProperty")}
        hint={t("defaultPropertyHint")}
        value={property}
        onChange={(e) => setProperty(e.target.value)}
      >
        {properties.map((p) => (
          <option key={p.id} value={p.id}>
            {p.street}, {p.postalCode} {p.city}
          </option>
        ))}
      </SelectField>
      <ErrorAlert message={error} />
      <div className="flex flex-wrap items-center gap-4">
        <SubmitButton busy={busy}>{t("allow")}</SubmitButton>
        <Link href="/konto" className="text-brand-700 underline">
          {t("cancel")}
        </Link>
      </div>
    </form>
  );
}
