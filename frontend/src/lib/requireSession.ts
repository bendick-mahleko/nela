import "server-only";
import { redirect } from "next/navigation";
import { fetchSession, type Session } from "./api/client";

/** Pages behind sign-in: anonymous visitors go to /anmelden and come back afterwards. */
export async function requireSession(returnTo: string): Promise<Session> {
  const session = await fetchSession();
  if (session.state !== "AUTHENTICATED") redirect(`/anmelden?next=${encodeURIComponent(returnTo)}`);
  return session;
}
