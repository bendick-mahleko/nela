"use client";

import { useRouter } from "next/navigation";
import { browserApi } from "@/lib/api/browser";

export function LogoutButton({ label }: { label: string }) {
  const router = useRouter();
  async function logout() {
    await browserApi.POST("/auth/logout");
    router.push("/");
    router.refresh();
  }
  return (
    <button type="button" onClick={logout} className="rounded px-2 py-1 text-white underline-offset-4 hover:underline">
      {label}
    </button>
  );
}
