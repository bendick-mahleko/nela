import { expect, test } from "@playwright/test";
import { expectAccessible, signedIn } from "./support";

/**
 * Build plan Stage 9 in the browser: the landlord consents to the ERIKA link on NELA's page and the
 * browser goes back to ERIKA's registered address with a one-time code. The code exchange, the push
 * and the rejections run over mutual TLS in ErikaLinkIT.
 */
test.describe("Stage 9: ERIKA link consent (full stack)", () => {
  test.skip(() => process.env.E2E_EXPECT_API !== "true", "API not part of this run");

  const RETURN = "http://localhost:3100/erika-test/rueckkehr";

  async function property(page: import("@playwright/test").Page) {
    const xsrf = (await page.context().cookies()).find((c) => c.name === "XSRF-TOKEN")?.value ?? "";
    const created = await page.request.post("/api/v1/properties", {
      headers: { "X-XSRF-TOKEN": decodeURIComponent(xsrf), "Idempotency-Key": crypto.randomUUID() },
      data: { street: "Lindenstraße 5", postalCode: "04109", city: "Leipzig", totalLivingArea: "130.00" },
    });
    expect(created.status()).toBe(201);
  }

  test("the landlord allows ERIKA to send invoices and goes back with a code", async ({ page }) => {
    await signedIn(page, "erika-consent");
    await property(page);
    await page.goto(`/verknuepfen/erika?redirect_uri=${encodeURIComponent(RETURN)}&state=abc123`);
    await expect(page.getByRole("heading", { name: "NELA mit ERIKA verknüpfen" })).toBeVisible();
    await expect(page.getByLabel("Haus für ERIKA-Rechnungen")).toHaveValue(/.+/);
    await expectAccessible(page);
    await page.getByRole("button", { name: "Erlauben" }).click();
    await page.waitForURL(/\/erika-test\/rueckkehr\?code=[A-Za-z0-9_%-]+&state=abc123$/);
  });

  test("an unknown return address is refused, and the account page shows the link status", async ({ page }) => {
    await signedIn(page, "erika-refused");
    await property(page);
    await page.goto(`/verknuepfen/erika?redirect_uri=${encodeURIComponent("https://evil.example/cb")}&state=x`);
    await page.getByRole("button", { name: "Erlauben" }).click();
    await expect(page.getByText("nicht von einer bekannten ERIKA-Adresse")).toBeVisible();
    await page.goto("/konto");
    await expect(page.getByTestId("erika-link")).toContainText("nicht mit ERIKA verknüpft");
    await expectAccessible(page);
  });
});
