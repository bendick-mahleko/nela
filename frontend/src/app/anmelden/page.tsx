import { getTranslations } from "next-intl/server";
import { redirect } from "next/navigation";
import { AuthCard } from "@/components/forms";
import { fetchSession } from "@/lib/api/client";
import { safeNext } from "@/lib/safeNext";
import { LoginForm } from "./LoginForm";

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
