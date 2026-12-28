"use client";

import { useTranslations } from "next-intl";
import { useCallback, useEffect, useState } from "react";
import { ErrorAlert, Field, SelectField, SubmitButton } from "@/components/forms";
import { browserApi, idempotencyKey, problemCode, type Invitation, type Member, type Role } from "@/lib/api/browser";

/** AC-03: the owner invites and removes helpers. */
export function Helpers() {
  const t = useTranslations("Account");
  const te = useTranslations("Errors");
  const [members, setMembers] = useState<Member[]>([]);
  const [invitations, setInvitations] = useState<Invitation[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = useCallback(async () => {
    const [m, i] = await Promise.all([browserApi.GET("/account/members"), browserApi.GET("/account/invitations")]);
    setMembers(m.data ?? []);
    setInvitations(i.data ?? []);
  }, []);

  useEffect(() => {
    (async () => {
      const [m, i] = await Promise.all([browserApi.GET("/account/members"), browserApi.GET("/account/invitations")]);
      setMembers(m.data ?? []);
      setInvitations(i.data ?? []);
    })();
  }, []);

  async function invite(form: FormData) {
    setBusy(true);
    setError(null);
    const { error } = await browserApi.POST("/account/invitations", {
      params: { header: { "Idempotency-Key": idempotencyKey() } },
      body: { email: String(form.get("inviteEmail")), role: String(form.get("inviteRole")) as Role },
    });
    setBusy(false);
    if (error) {
      const code = problemCode(error);
      return setError(te(["ALREADY_MEMBER", "VALIDATION_FAILED"].includes(code) ? code : "generic"));
    }
    await load();
  }

  async function withdraw(invitationId: string) {
    const { error } = await browserApi.DELETE("/account/invitations/{invitationId}", {
      params: { path: { invitationId } },
    });
    if (error) return setError(te("generic"));
    await load();
  }

  async function remove(userId: string) {
    const { error } = await browserApi.DELETE("/account/members/{userId}", { params: { path: { userId } } });
    if (error) return setError(te("generic"));
    await load();
  }

  return (
    <section aria-labelledby="helpers-title" className="space-y-3 rounded border border-slate-200 p-4">
      <h2 id="helpers-title" className="text-lg font-semibold">
        {t("helpers")}
      </h2>
      <p>{t("helpersIntro")}</p>
      <ErrorAlert message={error} />
      <ul className="divide-y divide-slate-200" data-testid="members">
        {members.map((m) => (
          <li key={m.userId} className="flex flex-wrap items-center justify-between gap-2 py-2">
            <span>
              {m.displayName} ({m.email}) – {t(`role${m.role}`)}
            </span>
            {m.role !== "OWNER" && (
              <button type="button" onClick={() => remove(m.userId)} className="text-red-800 underline">
                {t("remove")}
              </button>
            )}
          </li>
        ))}
        {invitations.map((i) => (
          <li key={i.id} className="flex flex-wrap items-center justify-between gap-2 py-2 text-slate-700">
            <span>
              {i.email} – {t(`role${i.role}`)}, {t("invited")}
            </span>
            <button type="button" onClick={() => withdraw(i.id)} className="text-red-800 underline">
              {t("withdrawInvitation")}
            </button>
          </li>
        ))}
      </ul>
      <form action={invite} method="post" className="space-y-3">
        <Field id="inviteEmail" type="email" label={t("inviteEmail")} required />
        <SelectField id="inviteRole" label={t("inviteRole")} hint={t("inviteRoleHint")} defaultValue="HELPER">
          <option value="HELPER">{t("roleHELPER")}</option>
          <option value="TAX_ADVISOR">{t("roleTAX_ADVISOR")}</option>
        </SelectField>
        <SubmitButton busy={busy}>{t("invite")}</SubmitButton>
      </form>
    </section>
  );
}
