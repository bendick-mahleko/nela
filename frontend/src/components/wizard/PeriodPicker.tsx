"use client";

import { useTranslations } from "next-intl";
import { useEffect, useState, type ReactNode } from "react";
import { SelectField } from "@/components/forms";
import { browserApi, type Period } from "@/lib/api/browser";
import { german } from "@/lib/format";

type Loaded =
  { state: "loading" } | { state: "noProperty" } | { state: "noPeriod" } | { state: "ready"; periods: Period[] };

/**
 * The statement period the distribution and review steps work on: the first property's newest
 * period, or the one the landlord picks. Periods are started in the costs step.
 */
export function PeriodPicker({ children }: { children: (period: Period) => ReactNode }) {
  const t = useTranslations("Distribution");
  const tc = useTranslations("Costs");
  const [loaded, setLoaded] = useState<Loaded>({ state: "loading" });
  const [selected, setSelected] = useState("");

  useEffect(() => {
    (async () => {
      const property = (await browserApi.GET("/properties")).data?.[0];
      if (!property) return setLoaded({ state: "noProperty" });
      const { data } = await browserApi.GET("/properties/{propertyId}/periods", {
        params: { path: { propertyId: property.id } },
      });
      const newest = data?.[0];
      if (!data || !newest) return setLoaded({ state: "noPeriod" });
      setSelected(newest.id);
      setLoaded({ state: "ready", periods: data });
    })();
  }, []);

  if (loaded.state === "loading") return null;
  if (loaded.state === "noProperty") return <p>{tc("noProperty")}</p>;
  if (loaded.state === "noPeriod") return <p>{t("noPeriod")}</p>;
  const period = loaded.periods.find((p) => p.id === selected) ?? loaded.periods[0];
  if (!period) return null;
  return (
    <div className="flex flex-col gap-8">
      {loaded.periods.length > 1 && (
        <div className="max-w-sm">
          <SelectField id="period" label={tc("period")} value={period.id} onChange={(e) => setSelected(e.target.value)}>
            {loaded.periods.map((p) => (
              <option key={p.id} value={p.id}>
                {tc("periodOption", { from: german(p.dateFrom), to: german(p.dateTo) })}
              </option>
            ))}
          </SelectField>
        </div>
      )}
      <div key={period.id}>{children(period)}</div>
    </div>
  );
}
