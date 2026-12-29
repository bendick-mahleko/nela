import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { AuthCard } from "@/components/forms";
import { api, fetchSession } from "@/lib/api/client";
import { SignupForm } from "../registrieren/SignupForm";
import { AcceptInvitation } from "./AcceptInvitation";

/** An invitation link for a helper or tax advisor (AC-03): sign up with the invited address, or accept while signed in. */
export default async function InvitationPage({ searchParams }: { searchParams: Promise<{ token?: string }> }) {
  const t = await getTranslations("Invitation");
  const token = (await searchParams).token ?? "";
  const preview = /^[A-Za-z0-9_-]{43}$/.test(token)
    ? (await api.GET("/invitations/{token}", { params: { path: { token } }, cache: "no-store" })).data
    : undefined;
  if (!preview || preview.state !== "VALID") {
    return (
      <AuthCard title={t("title")}>
        <p role="alert">{t("invalid")}</p>
      </AuthCard>
    );
  }
  const session = await fetchSession();
  const policy = (await api.GET("/auth/signup-policy", { cache: "no-store" })).data;
  return (
    <AuthCard title={t("title")}>
      <div className="space-y-4">
        <p>{t(preview.role === "TAX_ADVISOR" ? "introAdvisor" : "intro", { account: preview.accountName })}</p>
        {session.state === "AUTHENTICATED" ? (
          <AcceptInvitation token={token} role={preview.role} />
        ) : (
          <>
            <p>{t("signupBelow")}</p>
            <SignupForm
              termsVersion={policy?.termsVersion ?? ""}
              invitationToken={token}
              invitedEmail={preview.email}
            />
            <p className="text-sm">
              <Link
                href={`/anmelden?next=${encodeURIComponent(`/einladung?token=${token}`)}`}
                className="text-brand-700 underline"
              >
                {t("orLogin")}
              </Link>
            </p>
          </>
        )}
      </div>
    </AuthCard>
  );
}
