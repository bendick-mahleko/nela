"use client";

import { useTranslations } from "next-intl";
import { useEffect, useState } from "react";
import { browserApi, type Cost, type Period, type Property, type StatementVersion } from "@/lib/api/browser";
import { euroOf, german } from "@/lib/format";

type PeriodData = { period: Period; costs: Cost[]; versions: StatementVersion[] };
type PropertyData = { property: Property; periods: PeriodData[] };

/** Every property, its periods newest first: the finalised statements' documents and the cost list. */
export function Documents() {
  const t = useTranslations("Documents");
  const [data, setData] = useState<PropertyData[] | null>(null);

  useEffect(() => {
    (async () => {
      const properties = (await browserApi.GET("/properties")).data ?? [];
      const loaded = await Promise.all(
        properties.map(async (property) => {
          const periods =
            (
              await browserApi.GET("/properties/{propertyId}/periods", {
                params: { path: { propertyId: property.id } },
              })
            ).data ?? [];
          const details = await Promise.all(
            periods.map(async (period) => {
              const path = { params: { path: { periodId: period.id } } };
              const [costs, summaries] = await Promise.all([
                browserApi.GET("/periods/{periodId}/costs", path),
                browserApi.GET("/periods/{periodId}/statements", path),
              ]);
              const versions = await Promise.all(
                (summaries.data ?? []).map(
                  async (v) =>
                    (await browserApi.GET("/statements/{versionId}", { params: { path: { versionId: v.id } } })).data ??
                    v,
                ),
              );
              return { period, costs: (costs.data ?? []).filter((c) => !c.draft), versions };
            }),
          );
          return { property, periods: details };
        }),
      );
      setData(loaded);
    })();
  }, []);

  if (!data) return null;
  if (data.length === 0) return <p>{t("none")}</p>;
  return (
    <div className="flex flex-col gap-10">
      {data.map(({ property, periods }) => (
        <section key={property.id} aria-labelledby={`property-${property.id}`} className="flex flex-col gap-6">
          <h2 id={`property-${property.id}`} className="text-xl font-semibold">
            {property.street}, {property.postalCode} {property.city}
          </h2>
          {periods.length === 0 && <p>{t("noPeriods")}</p>}
          {periods.map((p) => (
            <PeriodDocuments key={p.period.id} data={p} />
          ))}
        </section>
      ))}
    </div>
  );
}

function PeriodDocuments({ data }: { data: PeriodData }) {
  const t = useTranslations("Documents");
  const td = useTranslations("Dispatch");
  const { period, costs, versions } = data;
  const total = costs.reduce((sum, c) => sum + Math.round(Number(c.amount) * 100), 0);
  const passable = costs.reduce((sum, c) => sum + Math.round(Number(c.passableAmount) * 100), 0);
  return (
    <section
      aria-labelledby={`period-${period.id}`}
      className="flex flex-col gap-3 rounded border border-slate-300 p-4"
      data-testid="period-documents"
    >
      <h3 id={`period-${period.id}`} className="text-lg font-semibold">
        {t("period", { from: german(period.dateFrom), to: german(period.dateTo) })}
      </h3>
      {versions.length === 0 ? (
        <p>{t("notFinalised")}</p>
      ) : (
        versions.map((v) => (
          <div key={v.id} className="space-y-1">
            <p className="font-medium">
              {td("versionLabel", { number: v.number, kind: v.kind, date: german(v.finalisedAt.slice(0, 10)) })}
            </p>
            <ul className="space-y-1">
              {v.documents
                .filter((d) => d.kind !== "TENANT")
                .map((d) => (
                  <li key={d.id}>
                    <a className="text-brand-700 underline" href={`/api/v1/statements/${v.id}/documents/${d.id}`}>
                      {td(`document.${d.kind}`, { name: "" })}
                    </a>
                  </li>
                ))}
            </ul>
          </div>
        ))
      )}
      <div className="overflow-x-auto">
        <table className="w-full min-w-96 text-left text-sm" data-testid="cost-list">
          <caption className="text-left font-medium">{t("costsTitle")}</caption>
          <thead>
            <tr className="border-b border-slate-300">
              <th scope="col" className="py-1 pr-3">
                {t("costDate")}
              </th>
              <th scope="col" className="py-1 pr-3">
                {t("costDescription")}
              </th>
              <th scope="col" className="py-1 pr-3 text-right">
                {t("costAmount")}
              </th>
              <th scope="col" className="py-1 pr-3 text-right">
                {t("costPassable")}
              </th>
              <th scope="col" className="py-1">
                {t("costReceipt")}
              </th>
            </tr>
          </thead>
          <tbody>
            {costs.map((c) => (
              <tr key={c.id} className="border-b border-slate-100">
                <td className="py-1 pr-3">{c.costDate ? german(c.costDate) : ""}</td>
                <td className="py-1 pr-3">{c.description}</td>
                <td className="py-1 pr-3 text-right">{euroOf(c.amount)}</td>
                <td className="py-1 pr-3 text-right">{euroOf(c.passableAmount)}</td>
                <td className="py-1">
                  {c.receiptId && (
                    <a className="text-brand-700 underline" href={`/api/v1/receipts/${c.receiptId}/file`}>
                      {t("open")}
                    </a>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
          <tfoot>
            <tr className="font-semibold">
              <td className="py-1 pr-3" colSpan={2}>
                {t("costTotal")}
              </td>
              <td className="py-1 pr-3 text-right">{euroOf((total / 100).toFixed(2))}</td>
              <td className="py-1 pr-3 text-right">{euroOf((passable / 100).toFixed(2))}</td>
              <td />
            </tr>
          </tfoot>
        </table>
      </div>
    </section>
  );
}
