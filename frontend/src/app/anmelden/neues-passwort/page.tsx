import { getTranslations } from "next-intl/server";
import { AuthCard } from "@/components/forms";
import { ResetForm } from "./ResetForm";

export default async function ResetPasswordPage({ searchParams }: { searchParams: Promise<{ token?: string }> }) {
  const t = await getTranslations("Reset");
  return (
    <AuthCard title={t("title")}>
      <ResetForm token={(await searchParams).token ?? ""} />
    </AuthCard>
  );
}
