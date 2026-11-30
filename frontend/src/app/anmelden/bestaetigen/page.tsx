import { getTranslations } from "next-intl/server";
import { AuthCard } from "@/components/forms";
import { VerifyEmail } from "./VerifyEmail";

export default async function VerifyPage({ searchParams }: { searchParams: Promise<{ token?: string }> }) {
  const t = await getTranslations("Verify");
  return (
    <AuthCard title={t("title")}>
      <VerifyEmail token={(await searchParams).token ?? ""} />
    </AuthCard>
  );
}
