import { getTranslations } from "next-intl/server";
import Link from "next/link";
import { fetchSession } from "@/lib/api/client";
import { BetaLink } from "./beta/BetaLink";
import { LogoutButton } from "./LogoutButton";

export async function UserMenu() {
  const t = await getTranslations("Nav");
  const session = await fetchSession();
  const link = "rounded px-2 py-1 text-white underline-offset-4 hover:underline";
  return (
    <nav aria-label={t("label")} className="ml-auto flex flex-wrap items-center gap-x-3 gap-y-1 text-sm">
      {session.state === "AUTHENTICATED" ? (
        <>
          <span className="text-slate-200" data-testid="account-name">
            {session.account?.name}
          </span>
          {session.role === "TAX_ADVISOR" ? (
            <Link href="/unterlagen" className={link}>
              {t("documents")}
            </Link>
          ) : (
            <Link href="/abrechnung" className={link}>
              {t("statement")}
            </Link>
          )}
          <Link href="/konto" className={link}>
            {t("account")}
          </Link>
          <BetaLink className={link} />
          <LogoutButton label={t("logout")} />
        </>
      ) : (
        <>
          <Link href="/anmelden" className={link}>
            {t("login")}
          </Link>
          <Link href="/registrieren" className={link}>
            {t("signup")}
          </Link>
        </>
      )}
    </nav>
  );
}
