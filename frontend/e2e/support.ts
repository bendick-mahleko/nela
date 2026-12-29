import AxeBuilder from "@axe-core/playwright";
import { expect, type APIRequestContext, type Page, type Locator } from "@playwright/test";

/** Mailpit catches NELA's mails in the local stack (infra/local/compose.yml). */
const mailpit = process.env.E2E_MAILPIT_URL ?? "http://localhost:8035";

export const PASSWORD = "eine-lange-sichere-passphrase";

export async function expectAccessible(page: Page) {
  const results = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
  expect(results.violations, JSON.stringify(results.violations, null, 2)).toEqual([]);
}

export function uniqueEmail(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.floor(Math.random() * 1e6)}@example.org`;
}

/** The token from the newest mail to [address] whose subject contains [subject]. */
export async function tokenFromMail(request: APIRequestContext, address: string, subject: string): Promise<string> {
  for (let i = 0; i < 60; i++) {
    const query = encodeURIComponent(`to:"${address}" subject:"${subject}"`);
    const found = await (await request.get(`${mailpit}/api/v1/search?query=${query}`)).json();
    if (found.messages?.length) {
      const message = await (await request.get(`${mailpit}/api/v1/message/${found.messages[0].ID}`)).json();
      const match = /token=([A-Za-z0-9_-]+)/.exec(message.Text);
      if (match?.[1]) return match[1];
    }
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new Error(`no mail to ${address} with subject ${subject}`);
}

/** Signs up through the API, confirms the address from the mail and signs in through the form. */
/**
 * Sign-in steps are rate-limited per client IP. Each signed-in test simulates its own client
 * (X-Forwarded-For, as ERIKA's tests do); in production Caddy sets this header itself.
 */
export async function simulateClient(page: Page) {
  const ip = `10.98.${Math.floor(Math.random() * 250)}.${Math.floor(Math.random() * 250) + 1}`;
  await page.context().setExtraHTTPHeaders({ "X-Forwarded-For": ip });
}

export async function signedIn(page: Page, prefix: string): Promise<string> {
  await simulateClient(page);
  const email = uniqueEmail(prefix);
  const policy = await (await page.request.get("/api/v1/auth/signup-policy")).json();
  await page.request.get("/api/v1/auth/session");
  const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
  const headers = { "X-XSRF-TOKEN": decodeURIComponent(xsrf) };
  const signup = await page.request.post("/api/v1/auth/signup", {
    headers,
    data: {
      email,
      password: PASSWORD,
      displayName: "Erika Test",
      accountName: `Haus ${prefix}`,
      termsAccepted: true,
      termsVersion: policy.termsVersion,
    },
  });
  expect(signup.status()).toBe(202);
  const token = await tokenFromMail(page.request, email, "bestätigen");
  expect((await page.request.post("/api/v1/auth/verify-email", { headers, data: { token } })).status()).toBe(204);
  await page.goto("/anmelden");
  await page.getByLabel("E-Mail-Adresse").fill(email);
  await page.getByLabel("Passwort").fill(PASSWORD);
  await page.getByRole("button", { name: "Anmelden" }).click();
  // Generous: the first sign-ins after a restart, or on a busy machine, take longer than the 5 s default.
  await expect(page).toHaveURL(/\/abrechnung\/objekt$/, { timeout: 15_000 });
  return email;
}

/**
 * Waits until autosave (useAutosave, NF-03) has stored the latest edit in [scope]. Saving starts 600 ms after the
 * last change and the status still shows the previous "saved" until then, so first wait past that delay; then give
 * the save itself time on a slow machine.
 */
export async function expectSaved(scope: Locator) {
  await scope.page().waitForTimeout(700);
  await expect(scope.locator('[data-save-state="saved"]').first()).toBeVisible({ timeout: 15_000 });
}
