import { getTranslations } from "next-intl/server";
import { fetchHealth } from "@/lib/api/client";

/**
 * Status of nela-api, its database, the nela bucket and nela-worker. Proves the walking
 * skeleton end to end in the browser (build plan Stage 1): nela-web → nela-api → database,
 * object storage and worker heartbeat.
 */
export async function HealthPanel() {
  const t = await getTranslations("Health");
  const health = await fetchHealth();

  return (
    <section aria-labelledby="health-title" className="rounded border border-slate-200 p-4" data-testid="health">
      <h2 id="health-title" className="text-lg font-semibold">
        {t("title")}
      </h2>
      {health === null ? (
        <p role="status">{t("unreachable")}</p>
      ) : (
        <>
          <p role="status" data-status={health.status}>
            {t(health.status)}
          </p>
          <ul className="mt-2 text-sm text-slate-800">
            <li>
              {t("database")}: {health.components.database.status}
            </li>
            <li>
              {t("objectStorage")}: {health.components.objectStorage.status}
            </li>
            <li>
              {t("worker")}: {health.components.worker.status}
            </li>
          </ul>
          <p className="mt-2 text-xs text-slate-700">
            {t("version", { version: health.version, engineVersion: health.engineVersion })}
          </p>
        </>
      )}
    </section>
  );
}
