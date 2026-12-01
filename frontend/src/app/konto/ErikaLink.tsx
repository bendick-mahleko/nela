"use client";

import { useTranslations } from "next-intl";
import { useEffect, useRef, useState } from "react";
import { ErrorAlert, SelectField } from "@/components/forms";
import { browserApi, type ErikaLink, type Property } from "@/lib/api/browser";

function dateTime(iso: string): string {
  return new Date(iso).toLocaleString("de-DE", { dateStyle: "medium", timeStyle: "short", timeZone: "Europe/Berlin" });
}

const NO_VERSION = `"0"`;

/** N8: the link with ERIKA – status, the property per supplier, and unlinking. Owner only. */
export function ErikaLinkSection() {
  const t = useTranslations("Erika");
  const [link, setLink] = useState<ErikaLink | null>(null);
  const [properties, setProperties] = useState<Property[]>([]);
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const etag = useRef(NO_VERSION);

  useEffect(() => {
    let alive = true;
    (async () => {
      const [l, p] = await Promise.all([browserApi.GET("/erika-link"), browserApi.GET("/properties")]);
      if (!alive) return;
      etag.current = l.response.headers.get("ETag") ?? NO_VERSION;
      setLink(l.data ?? null);
      setProperties(p.data ?? []);
    })();
    return () => {
      alive = false;
    };
  }, []);

  if (!link) return null;
  const label = (id?: string) => {
    const p = properties.find((x) => x.id === id);
    return p ? `${p.street}, ${p.postalCode} ${p.city}` : "";
  };

  async function save(next: ErikaLink) {
    if (!next.defaultPropertyId) return;
    setError(null);
    setMessage(null);
    const {
      data,
      error: problem,
      response,
    } = await browserApi.PUT("/erika-link", {
      params: { header: { "If-Match": etag.current } },
      body: { defaultPropertyId: next.defaultPropertyId, suppliers: next.suppliers },
    });
    if (problem || !data) return setError(t("saveError"));
    etag.current = response.headers.get("ETag") ?? etag.current;
    setLink(data);
    setMessage(t("saved"));
  }

  async function unlink() {
    await browserApi.DELETE("/erika-link");
    const { data } = await browserApi.GET("/erika-link");
    setLink(data ?? null);
  }

  return (
    <section aria-labelledby="erika-title" className="flex flex-col gap-3" data-testid="erika-link">
      <h2 id="erika-title" className="text-xl font-semibold">
        {t("title")}
      </h2>
      {!link.linked ? (
        <p>{t("notLinked")}</p>
      ) : (
        <>
          <p>
            {t("linked", { since: dateTime(link.linkedAt!) })}{" "}
            {link.lastUsedAt ? t("lastUsed", { at: dateTime(link.lastUsedAt) }) : t("neverUsed")}
          </p>
          <SelectField
            id="erika-default"
            label={t("defaultProperty")}
            value={link.defaultPropertyId}
            onChange={(e) => void save({ ...link, defaultPropertyId: e.target.value })}
          >
            {properties.map((p) => (
              <option key={p.id} value={p.id}>
                {label(p.id)}
              </option>
            ))}
          </SelectField>
          {link.suppliers.length > 0 && (
            <div className="flex flex-col gap-3">
              <p className="font-medium">{t("suppliers")}</p>
              {link.suppliers.map((s, i) => (
                <SelectField
                  key={s.supplier}
                  id={`erika-supplier-${i}`}
                  label={s.supplier}
                  value={s.propertyId ?? ""}
                  onChange={(e) =>
                    void save({
                      ...link,
                      suppliers: link.suppliers.map((x) =>
                        x.supplier === s.supplier ? { ...x, propertyId: e.target.value || undefined } : x,
                      ),
                    })
                  }
                >
                  <option value="">{t("useDefault", { property: label(link.defaultPropertyId) })}</option>
                  {properties.map((p) => (
                    <option key={p.id} value={p.id}>
                      {label(p.id)}
                    </option>
                  ))}
                </SelectField>
              ))}
            </div>
          )}
          <p role="status" className="text-sm text-slate-700">
            {message}
          </p>
          <ErrorAlert message={error} />
          <div>
            <button
              type="button"
              onClick={() => void unlink()}
              className="rounded border border-red-800 px-4 py-2 text-red-800"
            >
              {t("unlink")}
            </button>
          </div>
        </>
      )}
    </section>
  );
}
