import { getTranslations } from "next-intl/server";
import { AuthCard } from "@/components/forms";
import { api } from "@/lib/api/client";
import { SignupForm } from "./SignupForm";

export default async function SignupPage() {
  const t = await getTranslations("Signup");
  const { data } = await api.GET("/auth/signup-policy", { cache: "no-store" });
  return (
    <AuthCard title={t("title")}>
      <SignupForm termsVersion={data?.termsVersion ?? ""} />
    </AuthCard>
  );
}
