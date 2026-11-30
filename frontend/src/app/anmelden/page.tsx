import { getTranslations } from "next-intl/server";
import { redirect } from "next/navigation";
import { AuthCard } from "@/components/forms";
import { fetchSession } from "@/lib/api/client";
import { LoginForm } from "./LoginForm";

/** Only same-site paths are allowed as the target after sign-in (no open redirect). */
function safeNext(next: string | undefined): string {
  return next && next.startsWith("/") && !next.startsWith("//") ? next : "/abrechnung";
}

export default async function LoginPage({ searchParams }: { searchParams: Promise<{ next?: string }> }) {
  const next = safeNext((await searchParams).next);
  if ((await fetchSession()).state === "AUTHENTICATED") redirect(next);
  const t = await getTranslations("Login");
  return (
    <AuthCard title={t("title")}>
      <LoginForm next={next} />
    </AuthCard>
  );
}
