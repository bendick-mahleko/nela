"use client";

import { useTranslations } from "next-intl";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { ErrorAlert } from "@/components/forms";
import { browserApi, problemCode, type Session } from "@/lib/api/browser";

export function AcceptInvitation({ token, role }: { token: string; role: NonNullable<Session["role"]> }) {
  const t = useTranslations("Invitation");
  const te = useTranslations("Errors");
  const router = useRouter();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function accept() {
    setBusy(true);
    const { error } = await browserApi.POST("/invitations/{token}/accept", { params: { path: { token } } });
    setBusy(false);
    if (error) {
      const code = problemCode(error);
      return setError(
        te(["INVITATION_OTHER_ACCOUNT", "INVITATION_INVALID", "ALREADY_MEMBER"].includes(code) ? code : "generic"),
      );
    }
    router.push(role === "TAX_ADVISOR" ? "/unterlagen" : "/abrechnung");
    router.refresh();
  }

  return (
    <div className="space-y-3">
      <ErrorAlert message={error} />
      <button
        type="button"
        onClick={accept}
        disabled={busy}
        className="rounded bg-brand-700 px-4 py-2 font-semibold text-white hover:bg-brand-900 disabled:opacity-60"
      >
        {t("accept")}
      </button>
    </div>
  );
}
